#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include <fcitx-utils/log.h>
#include <libime/core/userlanguagemodel.h>
#include <libime/pinyin/pinyincontext.h>
#include <libime/pinyin/pinyindecoder.h>
#include <libime/pinyin/pinyindictionary.h>
#include <libime/pinyin/pinyinencoder.h>
#include <libime/pinyin/pinyinime.h>

using namespace libime;
using Clock = std::chrono::steady_clock;

namespace {

struct DatasetRow {
    std::string id;
    std::string domain;
    std::string hanzi;
    std::string segmentedPinyin;
    std::string qwerty;
    std::string t9Digits;
    size_t charLen = 0;
    size_t keyLen = 0;
};

struct SlowSample {
    std::string id;
    std::string domain;
    std::string prefix;
    size_t prefixLen = 0;
    double ms = 0.0;
};

struct ErrorSample {
    std::string id;
    std::string domain;
    std::string input;
    std::string ref;
    std::string pred;
};

struct DomainAgg {
    size_t evalCount = 0;
    size_t sent1Hits = 0;
    size_t sent5Hits = 0;
    size_t totalRefChars = 0;
    size_t totalEditDist = 0;
    size_t backspaceChecks = 0;
    size_t backspaceMismatches = 0;
    std::vector<double> typeMs;
    std::vector<double> backMs;
    std::vector<double> parseOnlyMs;
};

struct StageProfileAgg {
    std::vector<double> parseMs;
    std::vector<double> mergeMs;
    std::vector<double> buildLatticeMs;
    std::vector<double> forwardMs;
    std::vector<double> backwardMs;
    std::vector<double> candidatesMs;
    uint64_t totalTrieStates = 0;
    uint64_t totalMatchedPaths = 0;
    uint64_t totalDictCallbacks = 0;
    uint64_t totalLatticeNodes = 0;
    uint64_t totalBackwardPushes = 0;
    size_t maxTrieStates = 0;
    size_t maxMatchedPaths = 0;
    size_t maxDictCallbacks = 0;
    size_t samples = 0;

    void add(const PinyinProfileStats &st) {
        parseMs.push_back(st.parseUs / 1000.0);
        mergeMs.push_back(st.mergeUs / 1000.0);
        buildLatticeMs.push_back(st.buildLatticeUs / 1000.0);
        forwardMs.push_back(st.forwardSearchUs / 1000.0);
        backwardMs.push_back(st.backwardSearchUs / 1000.0);
        candidatesMs.push_back(st.candidatesUs / 1000.0);
        totalTrieStates += st.trieStatesVisited;
        totalMatchedPaths += st.matchedPathCount;
        totalDictCallbacks += st.dictCallbacks;
        totalLatticeNodes += st.latticeNodesAdded;
        totalBackwardPushes += st.backwardPushes;
        maxTrieStates = std::max(maxTrieStates, st.trieStatesVisited);
        maxMatchedPaths = std::max(maxMatchedPaths, st.matchedPathCount);
        maxDictCallbacks = std::max(maxDictCallbacks, st.dictCallbacks);
        samples++;
    }
};

double percentile(std::vector<double> vals, double p) {
    if (vals.empty()) {
        return 0.0;
    }
    std::sort(vals.begin(), vals.end());
    const double idx = (p / 100.0) * static_cast<double>(vals.size() - 1);
    const auto lo = static_cast<size_t>(std::floor(idx));
    const auto hi = static_cast<size_t>(std::ceil(idx));
    const double frac = idx - static_cast<double>(lo);
    return vals[lo] * (1.0 - frac) + vals[hi] * frac;
}

std::vector<uint32_t> utf8ToCodepoints(const std::string &s) {
    std::vector<uint32_t> out;
    size_t i = 0;
    while (i < s.size()) {
        const auto c = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0;
        size_t len = 1;
        if ((c & 0x80) == 0) {
            cp = c;
            len = 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | (static_cast<unsigned char>(s[i + 1]) & 0x3F);
            len = 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 2]) & 0x3F);
            len = 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(s[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 3]) & 0x3F);
            len = 4;
        } else {
            cp = c;
            len = 1;
        }
        out.push_back(cp);
        i += len;
    }
    return out;
}

size_t levenshteinUtf8(const std::string &a, const std::string &b) {
    const auto va = utf8ToCodepoints(a);
    const auto vb = utf8ToCodepoints(b);
    const size_t n = va.size();
    const size_t m = vb.size();
    std::vector<size_t> prev(m + 1), cur(m + 1);
    std::iota(prev.begin(), prev.end(), 0);
    for (size_t i = 1; i <= n; ++i) {
        cur[0] = i;
        for (size_t j = 1; j <= m; ++j) {
            const size_t cost = (va[i - 1] == vb[j - 1]) ? 0 : 1;
            cur[j] = std::min({prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost});
        }
        std::swap(prev, cur);
    }
    return prev[m];
}

std::string jsonEscape(const std::string &s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
        case '"':
            out += "\\\"";
            break;
        case '\\':
            out += "\\\\";
            break;
        case '\n':
            out += "\\n";
            break;
        case '\r':
            out += "\\r";
            break;
        case '\t':
            out += "\\t";
            break;
        default:
            if (c < 0x20) {
                char buf[8];
                std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                out += buf;
            } else {
                out.push_back(static_cast<char>(c));
            }
        }
    }
    return out;
}

std::vector<std::string> splitTab(const std::string &line) {
    std::vector<std::string> cols;
    size_t start = 0;
    while (true) {
        const size_t pos = line.find('\t', start);
        if (pos == std::string::npos) {
            cols.push_back(line.substr(start));
            break;
        }
        cols.push_back(line.substr(start, pos - start));
        start = pos + 1;
    }
    return cols;
}

std::vector<DatasetRow> loadDataset(const std::string &path) {
    std::ifstream fin(path);
    if (!fin) {
        throw std::runtime_error("Failed to open dataset: " + path);
    }
    std::vector<DatasetRow> rows;
    std::string line;
    bool first = true;
    while (std::getline(fin, line)) {
        if (!line.empty() && line.back() == '\r') {
            line.pop_back();
        }
        if (line.empty()) {
            continue;
        }
        if (first) {
            first = false;
            if (line.rfind("id\t", 0) == 0) {
                continue;
            }
        }
        auto cols = splitTab(line);
        if (cols.size() < 8) {
            continue;
        }
        DatasetRow r;
        r.id = cols[0];
        r.domain = cols[1];
        r.hanzi = cols[2];
        r.segmentedPinyin = cols[3];
        r.qwerty = cols[4];
        r.t9Digits = cols[5];
        r.charLen = std::stoul(cols[6]);
        r.keyLen = std::stoul(cols[7]);
        rows.push_back(std::move(r));
    }
    return rows;
}

std::string lengthBucket(size_t keyLen) {
    if (keyLen <= 10) {
        return "01_10";
    }
    if (keyLen <= 20) {
        return "11_20";
    }
    if (keyLen <= 30) {
        return "21_30";
    }
    return "31_plus";
}

void writeLatencyJson(std::ostream &os, const std::vector<double> &vals) {
    os << "{\"n\":" << vals.size()
       << ",\"p50\":" << percentile(vals, 50)
       << ",\"p95\":" << percentile(vals, 95)
       << ",\"p99\":" << percentile(vals, 99)
       << ",\"max\":" << percentile(vals, 100) << "}";
}

void printUsage(const char *prog) {
    std::cerr << "Usage: " << prog
              << " [--dataset TSV] [--mode qwerty|t9] [--dict PATH] [--lm PATH]"
                 " [--extra-dict PATH] [--iters N] [--warmup W]"
                 " [--nbest N] [--beam N] [--frame N]"
                 " [--t9-max-pos N] [--t9-max-paths N] [--t9-max-abbr-len N]"
                 " [--t9-no-abbrev] [--profile] [--json-out PATH]\n";
}

} // namespace

int main(int argc, char *argv[]) {
    std::string dictPath = "/root/libime_data/sc.dict";
    std::string lmPath = "/root/libime_data/zh_CN.lm";
    std::string datasetPath =
        "/mnt/d/local_workspace/1218_fcitx-android-t9/benchmark/datasets/"
        "zh_t9_bench_v1.tsv";
    std::string extraDictPath;
    std::string jsonOutPath;
    std::string mode = "qwerty";
    int iters = 2;
    int warmup = 1;
    size_t nbest = 2;
    size_t beamSize = Decoder::beamSizeDefault;
    size_t frameSize = Decoder::frameSizeDefault;
    T9Options t9Opts{};
    bool profile = false;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--dict" && i + 1 < argc) {
            dictPath = argv[++i];
        } else if (arg == "--lm" && i + 1 < argc) {
            lmPath = argv[++i];
        } else if (arg == "--extra-dict" && i + 1 < argc) {
            extraDictPath = argv[++i];
        } else if (arg == "--dataset" && i + 1 < argc) {
            datasetPath = argv[++i];
        } else if (arg == "--mode" && i + 1 < argc) {
            mode = argv[++i];
        } else if (arg == "--iters" && i + 1 < argc) {
            iters = std::stoi(argv[++i]);
        } else if (arg == "--warmup" && i + 1 < argc) {
            warmup = std::stoi(argv[++i]);
        } else if (arg == "--nbest" && i + 1 < argc) {
            nbest = std::stoul(argv[++i]);
        } else if (arg == "--beam" && i + 1 < argc) {
            beamSize = std::stoul(argv[++i]);
        } else if (arg == "--frame" && i + 1 < argc) {
            frameSize = std::stoul(argv[++i]);
        } else if (arg == "--t9-max-pos" && i + 1 < argc) {
            t9Opts.maxPositionsPerPath = std::stoul(argv[++i]);
        } else if (arg == "--t9-max-paths" && i + 1 < argc) {
            t9Opts.maxPathsPerNode = std::stoul(argv[++i]);
        } else if (arg == "--t9-max-abbr-len" && i + 1 < argc) {
            t9Opts.maxAbbrevInputLen = std::stoul(argv[++i]);
        } else if (arg == "--t9-tail-penalty" && i + 1 < argc) {
            t9Opts.tailPartialFuzzyFactor = std::stoul(argv[++i]);
        } else if (arg == "--t9-abbrev-penalty" && i + 1 < argc) {
            t9Opts.abbrevFuzzyFactor = std::stoul(argv[++i]);
        } else if (arg == "--t9-no-abbrev") {
            t9Opts.allowAbbrev = false;
        } else if (arg == "--profile") {
            profile = true;
        } else if (arg == "--json-out" && i + 1 < argc) {
            jsonOutPath = argv[++i];
        } else if (arg == "--help" || arg == "-h") {
            printUsage(argv[0]);
            return 0;
        } else {
            printUsage(argv[0]);
            return 1;
        }
    }

    if (mode != "qwerty" && mode != "t9") {
        std::cerr << "Invalid mode: " << mode << "\n";
        return 2;
    }

    fcitx::Log::setLogRule("libime=2");

    const auto loadStart = Clock::now();
    PinyinIME ime(std::make_unique<PinyinDictionary>(),
                  std::make_unique<UserLanguageModel>(lmPath.c_str()));
    ime.setNBest(nbest);
    ime.setBeamSize(beamSize);
    ime.setFrameSize(frameSize);
    ime.setWordCandidateLimit(15);
    ime.setPartialLongWordLimit(0);
    ime.dict()->load(PinyinDictionary::SystemDict, dictPath.c_str(),
                     PinyinDictFormat::Binary);
    if (!extraDictPath.empty()) {
        ime.dict()->addEmptyDict();
        ime.dict()->load(PinyinDictionary::UserDict + 1, extraDictPath.c_str(),
                         PinyinDictFormat::Binary);
    }
    ime.setFuzzyFlags(PinyinFuzzyFlag::None);
    ime.setScoreFilter(1.0F);
    const auto loadEnd = Clock::now();
    const double loadMs =
        std::chrono::duration<double, std::milli>(loadEnd - loadStart).count();

    const auto rows = loadDataset(datasetPath);

    std::map<std::string, DomainAgg> byDomain;
    std::map<std::string, std::vector<double>> typeByLenBucket;
    DomainAgg totalNonStress;
    StageProfileAgg stageProf;
    std::vector<double> allTypeMs;
    std::vector<double> allBackMs;
    std::vector<double> allParseOnlyMs;
    std::vector<SlowSample> slowest;
    std::vector<ErrorSample> errorSamples;

    const bool isT9 = (mode == "t9");

    for (const auto &row : rows) {
        const std::string &input = isT9 ? row.t9Digits : row.qwerty;
        if (input.empty()) {
            continue;
        }
        auto &dom = byDomain[row.domain];
        const std::string bucket = lengthBucket(input.size());

        for (int run = 0; run < warmup + iters; ++run) {
            PinyinContext ctx(&ime);
            if (isT9) {
                ctx.setUseT9(true);
                ctx.setT9Options(t9Opts);
            }
            const bool record = (run >= warmup);
            const bool lastRun = (run == warmup + iters - 1);
            if (profile && lastRun) {
                ctx.setProfileEnabled(true);
            }

            std::vector<std::string> forwardSentences;
            if (lastRun) {
                forwardSentences.reserve(input.size());
            }

            std::string prefix;
            prefix.reserve(input.size());
            for (char ch : input) {
                prefix.push_back(ch);
                if (record) {
                    const auto p0 = Clock::now();
                    auto g = isT9
                                 ? PinyinEncoder::parseUserT9(
                                       prefix, ime.fuzzyFlags(), t9Opts)
                                 : PinyinEncoder::parseUserPinyin(
                                       prefix, ime.fuzzyFlags());
                    const auto p1 = Clock::now();
                    (void)g.size();
                    const double pms =
                        std::chrono::duration<double, std::milli>(p1 - p0).count();
                    dom.parseOnlyMs.push_back(pms);
                    allParseOnlyMs.push_back(pms);
                }

                const std::string s(1, ch);
                const auto t0 = Clock::now();
                ctx.type(s);
                const auto t1 = Clock::now();
                const double ms =
                    std::chrono::duration<double, std::milli>(t1 - t0).count();

                if (record) {
                    dom.typeMs.push_back(ms);
                    allTypeMs.push_back(ms);
                    typeByLenBucket[bucket].push_back(ms);
                }
                if (lastRun) {
                    if (profile) {
                        stageProf.add(ctx.lastProfileStats());
                    }
                    forwardSentences.push_back(ctx.sentence());
                    slowest.push_back({row.id, row.domain, prefix, prefix.size(), ms});
                }
            }

            if (lastRun && !row.hanzi.empty()) {
                const std::string top1 = ctx.sentence();
                bool hit1 = (top1 == row.hanzi);
                bool hit5 = hit1;
                size_t rank = 0;
                for (const auto &cand : ctx.candidatesToCursor()) {
                    if (cand.toString() == row.hanzi) {
                        hit5 = true;
                        break;
                    }
                    if (++rank >= 5) {
                        break;
                    }
                }
                const size_t refChars = utf8ToCodepoints(row.hanzi).size();
                const size_t ed = levenshteinUtf8(top1, row.hanzi);

                dom.evalCount++;
                if (hit1) {
                    dom.sent1Hits++;
                } else if (row.domain != "stress" && errorSamples.size() < 25) {
                    errorSamples.push_back({row.id, row.domain, input, row.hanzi, top1});
                }
                if (hit5) {
                    dom.sent5Hits++;
                }
                dom.totalRefChars += refChars;
                dom.totalEditDist += ed;

                if (row.domain != "stress") {
                    totalNonStress.evalCount++;
                    if (hit1) {
                        totalNonStress.sent1Hits++;
                    }
                    if (hit5) {
                        totalNonStress.sent5Hits++;
                    }
                    totalNonStress.totalRefChars += refChars;
                    totalNonStress.totalEditDist += ed;
                }
            }

            for (size_t step = 0; step < input.size(); ++step) {
                const auto b0 = Clock::now();
                ctx.backspace();
                const auto b1 = Clock::now();
                const double bms =
                    std::chrono::duration<double, std::milli>(b1 - b0).count();
                if (record) {
                    dom.backMs.push_back(bms);
                    allBackMs.push_back(bms);
                }
                if (lastRun) {
                    const size_t remaining = input.size() - 1 - step;
                    const std::string expected =
                        (remaining == 0) ? "" : forwardSentences[remaining - 1];
                    dom.backspaceChecks++;
                    totalNonStress.backspaceChecks++;
                    if (ctx.sentence() != expected) {
                        dom.backspaceMismatches++;
                        totalNonStress.backspaceMismatches++;
                    }
                }
            }
        }
    }

    std::sort(slowest.begin(), slowest.end(),
              [](const SlowSample &a, const SlowSample &b) { return a.ms > b.ms; });
    if (slowest.size() > 15) {
        slowest.resize(15);
    }

    auto calcAcc = [](size_t num, size_t den) {
        return den == 0 ? 0.0 : (100.0 * static_cast<double>(num) / static_cast<double>(den));
    };
    auto calcCharAcc = [](size_t ed, size_t totalChars) {
        if (totalChars == 0) {
            return 0.0;
        }
        const double cer = static_cast<double>(ed) / static_cast<double>(totalChars);
        return std::max(0.0, (1.0 - cer) * 100.0);
    };

    std::cout << std::fixed << std::setprecision(3);
    std::cout << "=== libime_bench (" << mode << ") ===\n";
    std::cout << "Dataset: " << datasetPath << " (" << rows.size() << " cases)\n";
    std::cout << "Load time: " << loadMs << " ms | nbest=" << nbest
              << " beam=" << beamSize << " frame=" << frameSize
              << " warmup=" << warmup << " iters=" << iters;
    if (isT9) {
        std::cout << " | t9(abbr=" << t9Opts.allowAbbrev
                  << ", maxAbbrLen=" << t9Opts.maxAbbrevInputLen
                  << ", maxPos=" << t9Opts.maxPositionsPerPath
                  << ", maxPaths=" << t9Opts.maxPathsPerNode << ")";
    }
    std::cout << "\n\n";

    std::cout << "[Accuracy (non-stress eval=" << totalNonStress.evalCount << ")]\n";
    std::cout << "  OVERALL    Sent@1=" << std::setprecision(2)
              << calcAcc(totalNonStress.sent1Hits, totalNonStress.evalCount)
              << "%  Sent@5=" << calcAcc(totalNonStress.sent5Hits, totalNonStress.evalCount)
              << "%  CharAcc@1=" << calcCharAcc(totalNonStress.totalEditDist, totalNonStress.totalRefChars)
              << "% (" << totalNonStress.sent1Hits << "/" << totalNonStress.evalCount << ")\n";
    for (const auto &[domName, d] : byDomain) {
        if (d.evalCount == 0) {
            continue;
        }
        std::cout << "  " << std::left << std::setw(10) << domName
                  << " Sent@1=" << calcAcc(d.sent1Hits, d.evalCount)
                  << "%  Sent@5=" << calcAcc(d.sent5Hits, d.evalCount)
                  << "%  CharAcc@1=" << calcCharAcc(d.totalEditDist, d.totalRefChars)
                  << "% (" << d.sent1Hits << "/" << d.evalCount << ")\n";
    }

    std::cout << std::setprecision(3) << "\n[Latency (ms)]\n";
    std::cout << "  ALL type   (n=" << allTypeMs.size()
              << "): P50=" << percentile(allTypeMs, 50)
              << " P95=" << percentile(allTypeMs, 95)
              << " P99=" << percentile(allTypeMs, 99)
              << " max=" << percentile(allTypeMs, 100) << "\n";
    std::cout << "  ALL parse  (n=" << allParseOnlyMs.size()
              << "): P50=" << percentile(allParseOnlyMs, 50)
              << " P95=" << percentile(allParseOnlyMs, 95)
              << " P99=" << percentile(allParseOnlyMs, 99)
              << " max=" << percentile(allParseOnlyMs, 100) << "\n";
    std::cout << "  ALL back   (n=" << allBackMs.size()
              << "): P50=" << percentile(allBackMs, 50)
              << " P95=" << percentile(allBackMs, 95)
              << " P99=" << percentile(allBackMs, 99)
              << " max=" << percentile(allBackMs, 100) << "\n";
    for (const auto &[domName, d] : byDomain) {
        std::cout << "  dom=" << std::left << std::setw(10) << domName
                  << " type P50=" << percentile(d.typeMs, 50)
                  << " P95=" << percentile(d.typeMs, 95)
                  << " P99=" << percentile(d.typeMs, 99)
                  << " max=" << percentile(d.typeMs, 100) << "\n";
    }
    for (const auto &[bName, vec] : typeByLenBucket) {
        std::cout << "  len=" << std::left << std::setw(10) << bName
                  << " type P50=" << percentile(vec, 50)
                  << " P95=" << percentile(vec, 95)
                  << " P99=" << percentile(vec, 99)
                  << " max=" << percentile(vec, 100) << "\n";
    }

    if (profile && stageProf.samples > 0) {
        const double inv = 1.0 / static_cast<double>(stageProf.samples);
        std::cout << "\n[Stage Profile (lastRun n=" << stageProf.samples << ")]\n";
        std::cout << "  parse          P50=" << percentile(stageProf.parseMs, 50)
                  << " P95=" << percentile(stageProf.parseMs, 95)
                  << " max=" << percentile(stageProf.parseMs, 100) << " ms\n";
        std::cout << "  merge          P50=" << percentile(stageProf.mergeMs, 50)
                  << " P95=" << percentile(stageProf.mergeMs, 95)
                  << " max=" << percentile(stageProf.mergeMs, 100) << " ms\n";
        std::cout << "  build_lattice  P50=" << percentile(stageProf.buildLatticeMs, 50)
                  << " P95=" << percentile(stageProf.buildLatticeMs, 95)
                  << " max=" << percentile(stageProf.buildLatticeMs, 100) << " ms\n";
        std::cout << "  forward_search P50=" << percentile(stageProf.forwardMs, 50)
                  << " P95=" << percentile(stageProf.forwardMs, 95)
                  << " max=" << percentile(stageProf.forwardMs, 100) << " ms\n";
        std::cout << "  backward_nbest P50=" << percentile(stageProf.backwardMs, 50)
                  << " P95=" << percentile(stageProf.backwardMs, 95)
                  << " max=" << percentile(stageProf.backwardMs, 100) << " ms\n";
        std::cout << "  candidates     P50=" << percentile(stageProf.candidatesMs, 50)
                  << " P95=" << percentile(stageProf.candidatesMs, 95)
                  << " max=" << percentile(stageProf.candidatesMs, 100) << " ms\n";
        std::cout << "  avg/max trieStates=" << (stageProf.totalTrieStates * inv) << "/" << stageProf.maxTrieStates
                  << " matchedPaths=" << (stageProf.totalMatchedPaths * inv) << "/" << stageProf.maxMatchedPaths
                  << " dictCallbacks=" << (stageProf.totalDictCallbacks * inv) << "/" << stageProf.maxDictCallbacks
                  << " avgLatticeNodes=" << (stageProf.totalLatticeNodes * inv)
                  << " avgBackwardPushes=" << (stageProf.totalBackwardPushes * inv) << "\n";
    }

    std::cout << "\n[Backspace Consistency] mismatches="
              << totalNonStress.backspaceMismatches << "/"
              << totalNonStress.backspaceChecks << "\n";

    std::cout << "\n[Top-10 Slowest Keystrokes]\n";
    for (size_t i = 0; i < std::min<size_t>(10, slowest.size()); ++i) {
        const auto &s = slowest[i];
        std::cout << "  #" << (i + 1) << " " << s.ms << " ms | " << s.id
                  << " (len=" << s.prefixLen << ") " << s.prefix << "\n";
    }

    if (!jsonOutPath.empty()) {
        std::ofstream fout(jsonOutPath);
        fout << std::fixed << std::setprecision(4);
        fout << "{\n";
        fout << "  \"mode\": \"" << jsonEscape(mode) << "\",\n";
        fout << "  \"dataset\": \"" << jsonEscape(datasetPath) << "\",\n";
        fout << "  \"dict\": \"" << jsonEscape(dictPath) << "\",\n";
        fout << "  \"lm\": \"" << jsonEscape(lmPath) << "\",\n";
        fout << "  \"extra_dict\": \"" << jsonEscape(extraDictPath) << "\",\n";
        fout << "  \"config\": {\"nbest\":" << nbest << ",\"beam\":" << beamSize
             << ",\"frame\":" << frameSize << ",\"warmup\":" << warmup
             << ",\"iters\":" << iters
             << ",\"t9_allow_abbrev\":" << (t9Opts.allowAbbrev ? "true" : "false")
             << ",\"t9_max_abbr_len\":" << t9Opts.maxAbbrevInputLen
             << ",\"t9_max_pos\":" << t9Opts.maxPositionsPerPath
             << ",\"t9_max_paths\":" << t9Opts.maxPathsPerNode
             << ",\"t9_tail_penalty\":" << t9Opts.tailPartialFuzzyFactor
             << ",\"t9_abbrev_penalty\":" << t9Opts.abbrevFuzzyFactor << "},\n";
        fout << "  \"load_ms\": " << loadMs << ",\n";
        fout << "  \"overall_accuracy\": {"
             << "\"eval_count\":" << totalNonStress.evalCount
             << ",\"sent1_hits\":" << totalNonStress.sent1Hits
             << ",\"sent5_hits\":" << totalNonStress.sent5Hits
             << ",\"sent1_pct\":" << calcAcc(totalNonStress.sent1Hits, totalNonStress.evalCount)
             << ",\"sent5_pct\":" << calcAcc(totalNonStress.sent5Hits, totalNonStress.evalCount)
             << ",\"char_acc1_pct\":" << calcCharAcc(totalNonStress.totalEditDist, totalNonStress.totalRefChars)
             << ",\"edit_dist\":" << totalNonStress.totalEditDist
             << ",\"ref_chars\":" << totalNonStress.totalRefChars << "},\n";
        fout << "  \"backspace_consistency\": {\"checks\":" << totalNonStress.backspaceChecks
             << ",\"mismatches\":" << totalNonStress.backspaceMismatches << "},\n";
        fout << "  \"latency_ms\": {\n";
        fout << "    \"all_type\": ";
        writeLatencyJson(fout, allTypeMs);
        fout << ",\n    \"all_parse_only\": ";
        writeLatencyJson(fout, allParseOnlyMs);
        fout << ",\n    \"all_backspace\": ";
        writeLatencyJson(fout, allBackMs);
        fout << "\n  },\n";
        if (profile && stageProf.samples > 0) {
            fout << "  \"stage_profile_ms\": {\n";
            fout << "    \"parse\": ";
            writeLatencyJson(fout, stageProf.parseMs);
            fout << ",\n    \"merge\": ";
            writeLatencyJson(fout, stageProf.mergeMs);
            fout << ",\n    \"build_lattice\": ";
            writeLatencyJson(fout, stageProf.buildLatticeMs);
            fout << ",\n    \"forward_search\": ";
            writeLatencyJson(fout, stageProf.forwardMs);
            fout << ",\n    \"backward_nbest\": ";
            writeLatencyJson(fout, stageProf.backwardMs);
            fout << ",\n    \"candidates\": ";
            writeLatencyJson(fout, stageProf.candidatesMs);
            fout << ",\n    \"max_trie_states\": " << stageProf.maxTrieStates
                 << ",\n    \"max_matched_paths\": " << stageProf.maxMatchedPaths
                 << ",\n    \"max_dict_callbacks\": " << stageProf.maxDictCallbacks << "\n";
            fout << "  },\n";
        }
        fout << "  \"by_domain\": {\n";
        size_t di = 0;
        for (const auto &[domName, d] : byDomain) {
            fout << "    \"" << jsonEscape(domName) << "\": {"
                 << "\"eval_count\":" << d.evalCount
                 << ",\"sent1_pct\":" << calcAcc(d.sent1Hits, d.evalCount)
                 << ",\"sent5_pct\":" << calcAcc(d.sent5Hits, d.evalCount)
                 << ",\"char_acc1_pct\":" << calcCharAcc(d.totalEditDist, d.totalRefChars)
                 << ",\"type_ms\":";
            writeLatencyJson(fout, d.typeMs);
            fout << ",\"back_ms\":";
            writeLatencyJson(fout, d.backMs);
            fout << "}" << (++di < byDomain.size() ? "," : "") << "\n";
        }
        fout << "  },\n";
        fout << "  \"by_key_len\": {\n";
        size_t li = 0;
        for (const auto &[bName, vec] : typeByLenBucket) {
            fout << "    \"" << jsonEscape(bName) << "\": ";
            writeLatencyJson(fout, vec);
            fout << (++li < typeByLenBucket.size() ? "," : "") << "\n";
        }
        fout << "  },\n";
        fout << "  \"slowest_keystrokes\": [\n";
        for (size_t i = 0; i < slowest.size(); ++i) {
            const auto &s = slowest[i];
            fout << "    {\"id\":\"" << jsonEscape(s.id) << "\",\"domain\":\""
                 << jsonEscape(s.domain) << "\",\"prefix\":\"" << jsonEscape(s.prefix)
                 << "\",\"len\":" << s.prefixLen << ",\"ms\":" << s.ms << "}"
                 << (i + 1 < slowest.size() ? "," : "") << "\n";
        }
        fout << "  ],\n";
        fout << "  \"error_samples\": [\n";
        for (size_t i = 0; i < errorSamples.size(); ++i) {
            const auto &e = errorSamples[i];
            fout << "    {\"id\":\"" << jsonEscape(e.id) << "\",\"domain\":\""
                 << jsonEscape(e.domain) << "\",\"input\":\"" << jsonEscape(e.input)
                 << "\",\"ref\":\"" << jsonEscape(e.ref) << "\",\"pred\":\""
                 << jsonEscape(e.pred) << "\"}"
                 << (i + 1 < errorSamples.size() ? "," : "") << "\n";
        }
        fout << "  ]\n";
        fout << "}\n";
        std::cout << "\nSaved JSON report to: " << jsonOutPath << "\n";
    }

    return 0;
}
