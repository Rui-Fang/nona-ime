#include <algorithm>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <limits>
#include <memory>
#include <string>
#include <vector>

#include <fcitx-utils/log.h>
#include <libime/core/userlanguagemodel.h>
#include <libime/pinyin/pinyincontext.h>
#include <libime/pinyin/pinyindecoder.h>
#include <libime/pinyin/pinyindictionary.h>
#include <libime/pinyin/pinyinencoder.h>
#include <libime/pinyin/pinyinime.h>

using namespace libime;

namespace {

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

} // namespace

int main() {
    fcitx::Log::setLogRule("libime=2");

    PinyinIME ime(std::make_unique<PinyinDictionary>(),
                  std::make_unique<UserLanguageModel>("/root/libime_data/zh_CN.lm"));
    ime.setNBest(2);
    ime.dict()->load(PinyinDictionary::SystemDict, "/root/libime_data/sc.dict",
                     PinyinDictFormat::Binary);
    ime.setFuzzyFlags(PinyinFuzzyFlag::None);
    ime.setScoreFilter(1.0F);

    // 1. Inspect sc.dict DATrie value distribution
    {
        const auto *trie = ime.dict()->trie(PinyinDictionary::SystemDict);
        size_t total = 0;
        size_t zeroCount = 0;
        size_t negCount = 0;
        size_t posCount = 0;
        float minV = std::numeric_limits<float>::max();
        float maxV = -std::numeric_limits<float>::max();
        size_t singleSylCount = 0;
        trie->foreach([&](float v, size_t len, uint64_t pos) {
            total++;
            if (v == 0.0F) {
                zeroCount++;
            } else if (v < 0.0F) {
                negCount++;
            } else {
                posCount++;
            }
            minV = std::min(minV, v);
            maxV = std::max(maxV, v);
            if (len >= 3) {
                // quick check of single syllable vs multi
                std::string s;
                trie->suffix(s, len, pos);
                if (s.size() > 2 && s[2] == '!') {
                    singleSylCount++;
                }
            }
            return true;
        });
        std::cout << "=== sc.dict DATrie value stats ===\n";
        std::cout << "total=" << total << " singleSyl=" << singleSylCount
                  << " zero=" << zeroCount << " neg=" << negCount
                  << " pos=" << posCount << " min=" << minV << " max=" << maxV
                  << "\n";

        auto dumpPy = [&](const char *py) {
            auto enc = PinyinEncoder::encodeFullPinyin(py);
            std::vector<std::tuple<float, float, std::string>> items;
            ime.dict()->matchWords(
                enc.data(), enc.size(),
                [&](std::string_view, std::string_view hz, float val) {
                    items.emplace_back(val, ime.model()->singleWordScore(hz),
                                       std::string(hz));
                    return true;
                });
            std::sort(items.begin(), items.end(),
                      [](const auto &a, const auto &b) {
                          return std::get<1>(a) > std::get<1>(b);
                      });
            std::cout << "  matchWords(" << py << "): count=" << items.size()
                      << ", top 6 by LM score:\n";
            for (size_t i = 0; i < std::min<size_t>(6, items.size()); ++i) {
                std::cout << "    " << std::get<2>(items[i])
                          << " trieVal=" << std::get<0>(items[i])
                          << " lmScore=" << std::get<1>(items[i]) << "\n";
            }
            if (items.size() > 6) {
                auto &last = items.back();
                std::cout << "    (worst) " << std::get<2>(last)
                          << " trieVal=" << std::get<0>(last)
                          << " lmScore=" << std::get<1>(last) << "\n";
            }
        };
        dumpPy("shi");
        dumpPy("ce'shi");
        dumpPy("zhong'guo");
    }

    // 2. Diagnose T9 backspace mismatches & tail-partial accuracy errors
    std::ifstream fin(
        "/mnt/d/local_workspace/1218_fcitx-android-t9/benchmark/datasets/"
        "zh_t9_bench_v1.tsv");
    std::string line;
    std::getline(fin, line); // header

    T9Options opts{};
    opts.allowAbbrev = false;
    opts.maxPositionsPerPath = 0;
    opts.maxPathsPerNode = 0;

    PinyinContext ctx(&ime);
    ctx.setUseT9(true);
    ctx.setT9Options(opts);

    PinyinContext freshCtx(&ime);
    freshCtx.setUseT9(true);
    freshCtx.setT9Options(opts);

    size_t mismatchCount = 0;
    size_t totalErrors = 0;
    size_t tailPartialErrors = 0;
    size_t tailWrongDigitsErrors = 0;

    std::cout << "\n=== Backspace Mismatches (t9_exact_noabbr) ===\n";
    while (std::getline(fin, line)) {
        if (!line.empty() && line.back() == '\r') {
            line.pop_back();
        }
        if (line.empty()) {
            continue;
        }
        auto cols = splitTab(line);
        if (cols.size() < 8) {
            continue;
        }
        const std::string &id = cols[0];
        const std::string &domain = cols[1];
        const std::string &hanzi = cols[2];
        const std::string &segPy = cols[3];
        const std::string &input = cols[5];

        ctx.clear();
        std::vector<std::string> fwdTop1(input.size());
        std::vector<float> fwdScore(input.size(), 0.0F);
        std::vector<std::string> fwdPreedit(input.size());

        for (size_t i = 0; i < input.size(); ++i) {
            ctx.type(input.substr(i, 1));
            const auto &cands = ctx.candidatesToCursor();
            if (!cands.empty()) {
                fwdTop1[i] = cands[0].toString();
                fwdScore[i] = cands[0].score();
                fwdPreedit[i] = ctx.preedit();
            }
        }

        // Check full-sentence error classification
        if (domain != "stress" && !ctx.candidatesToCursor().empty()) {
            const auto &top0 = ctx.candidatesToCursor()[0];
            if (top0.toString() != hanzi) {
                totalErrors++;
                // Check if last node's encoded pinyin has length > last segment digits!
                const auto &sent = top0.sentence();
                if (!sent.empty()) {
                    const auto *lastNode = sent.back();
                    const auto &path = lastNode->path();
                    const auto &enc =
                        lastNode->as<PinyinLatticeNode>().encodedPinyin();
                    if (path.size() >= 2 && enc.size() >= 2) {
                        size_t lastSegLen = path[path.size() - 1]->index() -
                                            path[path.size() - 2]->index();
                        auto init = static_cast<PinyinInitial>(enc[enc.size() - 2]);
                        auto fin = static_cast<PinyinFinal>(enc[enc.size() - 1]);
                        std::string lastPy =
                            PinyinEncoder::initialFinalToPinyinString(init, fin);
                        std::string lastPyDigits =
                            PinyinEncoder::pinyinToT9Digits(lastPy);
                        if (lastPyDigits.size() > lastSegLen) {
                            tailPartialErrors++;
                            if (tailPartialErrors <= 15) {
                                std::cout << "  [TAIL-PARTIAL-ERR] " << id
                                          << " ref=" << hanzi << " (" << segPy
                                          << ") pred=" << top0.toString()
                                          << " preedit=[" << ctx.preedit()
                                          << "] lastSegLen=" << lastSegLen
                                          << " lastPy=" << lastPy << "\n";
                            }
                        } else if (lastPyDigits !=
                                   input.substr(input.size() - lastSegLen)) {
                            tailWrongDigitsErrors++;
                        }
                    }
                }
            }
        }

        for (size_t i = input.size(); i-- > 0;) {
            ctx.backspace();
            if (i > 0) {
                const auto &cands = ctx.candidatesToCursor();
                std::string backTop = cands.empty() ? "" : cands[0].toString();
                if (backTop != fwdTop1[i - 1]) {
                    mismatchCount++;
                    freshCtx.clear();
                    std::string pref = input.substr(0, i);
                    freshCtx.type(pref);
                    std::string freshTop =
                        freshCtx.candidatesToCursor().empty()
                            ? ""
                            : freshCtx.candidatesToCursor()[0].toString();
                    float freshScore =
                        freshCtx.candidatesToCursor().empty()
                            ? 0.0F
                            : freshCtx.candidatesToCursor()[0].score();
                    float backScore = cands.empty() ? 0.0F : cands[0].score();
                    std::cout << "  [MISMATCH #" << mismatchCount << "] " << id
                              << " prefLen=" << i << "/" << input.size()
                              << " pref=" << pref << "\n"
                              << "    fwd  =" << fwdTop1[i - 1]
                              << " (score=" << std::setprecision(7)
                              << fwdScore[i - 1] << ", py=" << fwdPreedit[i - 1]
                              << ")\n"
                              << "    back =" << backTop
                              << " (score=" << backScore
                              << ", py=" << ctx.preedit() << ")\n"
                              << "    fresh=" << freshTop
                              << " (score=" << freshScore
                              << ", py=" << freshCtx.preedit() << ")\n";
                }
            }
        }
    }
    std::cout << "\nSummary: mismatches=" << mismatchCount
              << ", nonStressErrors=" << totalErrors
              << ", tailPartialErrors=" << tailPartialErrors
              << ", tailWrongDigitsErrors=" << tailWrongDigitsErrors << "\n";
    return 0;
}
