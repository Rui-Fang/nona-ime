#include <algorithm>
#include <cassert>
#include <chrono>
#include <iostream>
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

void check(bool cond, const char *msg) {
    if (!cond) {
        std::cerr << "FAIL: " << msg << "\n";
        std::exit(1);
    }
}

std::vector<std::string> topK(const PinyinContext &ctx, size_t k = 5) {
    std::vector<std::string> res;
    for (const auto &c : ctx.candidatesToCursor()) {
        res.push_back(c.toString());
        if (res.size() >= k) {
            break;
        }
    }
    return res;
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

    // Test 1: Static T9 mapping
    check(PinyinEncoder::pinyinToT9Digits("ni'hao") == "64426", "ni'hao -> 64426");
    check(PinyinEncoder::pinyinToT9Digits("ceshimoxingxingneng") == "2374466946494646364",
          "ceshimoxingxingneng digits");
    {
        auto s64 = PinyinEncoder::t9CompleteSyllables("64");
        check(std::find(s64.begin(), s64.end(),
                        PinyinSyllable(PinyinInitial::N, PinyinFinal::I)) != s64.end(),
              "64 contains ni");
        check(std::find(s64.begin(), s64.end(),
                        PinyinSyllable(PinyinInitial::M, PinyinFinal::I)) != s64.end(),
              "64 contains mi");
        auto s683 = PinyinEncoder::t9CompleteSyllables("683");
        check(std::find(s683.begin(), s683.end(),
                        PinyinSyllable(PinyinInitial::N, PinyinFinal::VE)) != s683.end(),
              "683 contains nve");
    }
    std::cout << "[PASS] Test 1: static T9 mapping\n";

    // Test 2: parseUserT9 graph invariants & high-collision merge speed
    {
        std::string rep2(20, '2');
        auto g1 = PinyinEncoder::parseUserT9(rep2);
        check(g1.checkGraph(), "rep2(20) checkGraph");
        auto g2 = PinyinEncoder::parseUserT9(rep2 + "2");
        check(g2.checkGraph(), "rep2(21) checkGraph");
        auto t0 = std::chrono::steady_clock::now();
        g1.merge(g2);
        auto t1 = std::chrono::steady_clock::now();
        double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        check(ms < 5.0, "rep2(20)->rep2(21) merge must be < 5ms");
        std::cout << "[PASS] Test 2: graph invariants & rep2(20) merge = " << ms << " ms\n";
    }

    // Test 3: Core T9 decoding accuracy on anchors
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        for (char c : std::string("64426")) {
            ctx.type(std::string(1, c));
        }
        check(ctx.sentence() == "你好", "64426 -> 你好");

        ctx.clear();
        for (char c : std::string("2374466946494646364")) {
            ctx.type(std::string(1, c));
        }
        std::cout << "  anchor_19 T9 top1=" << ctx.sentence()
                  << " preedit=" << ctx.preedit() << "\n";
        check(ctx.sentence() == "测试模型性能", "anchor_19 -> 测试模型性能");

        ctx.clear();
        for (char c : std::string("946644867366469464264")) {
            ctx.type(std::string(1, c));
        }
        std::cout << "  phrase_21 T9 top1=" << ctx.sentence()
                  << " preedit=" << ctx.preedit() << "\n";
        check(ctx.sentence() == "中国人民银行", "phrase_21 -> 中国人民银行");
    }
    std::cout << "[PASS] Test 3: core T9 decoding\n";

    // Test 4 & 5: Hard syllable locking preserves cross-syllable whole-word matching + revision guard
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        auto rev0 = ctx.t9Revision();
        auto opts = ctx.t9SyllableOptions();
        check(!opts.empty(), "64426 left-column options non-empty");

        // Stale revision must be rejected
        check(!ctx.lockT9Syllable(rev0 + 999, 0, 2,
                                  PinyinSyllable(PinyinInitial::N, PinyinFinal::I)),
              "stale revision rejected");

        // Lock [0,2) = ni, verify "你好" is preserved and matches unlocked QWERTY structure
        check(ctx.lockT9Syllable(rev0, 0, 2,
                                 PinyinSyllable(PinyinInitial::N, PinyinFinal::I)),
              "lock ni succeeded");
        check(ctx.sentence() == "你好", "lock ni preserves 你好");

        // Verify cross-syllable whole-word match across locked boundary explicitly on "测试" (23744)
        {
            PinyinContext wctx(&ime);
            wctx.setUseT9(true);
            wctx.type("23744");
            auto wr = wctx.t9Revision();
            check(wctx.lockT9Syllable(wr, 0, 2,
                                      PinyinSyllable(PinyinInitial::C, PinyinFinal::E)),
                  "lock ce on 23744");
            check(wctx.sentence() == "测试", "locked ce + 744 -> 测试");
            check(!wctx.candidates().empty() &&
                      wctx.candidates()[0].sentence().size() == 1 &&
                      wctx.candidates()[0].sentence()[0]->word() == "测试",
                  "测试 remains a single whole-word lattice node across locked boundary");
        }

        // Frontier should now advance to offset 2 ("426") -> hao/han/gao/gan
        auto opts2 = ctx.t9SyllableOptions();
        check(!opts2.empty() && opts2[0].begin == 2, "frontier advanced to 2 after lock");

        // Boundary disambiguation: 9426 (xian vs xi'an)
        ctx.clear();
        ctx.type("9426");
        auto r1 = ctx.t9Revision();
        check(ctx.lockT9Syllable(r1, 0, 2,
                                 PinyinSyllable(PinyinInitial::X, PinyinFinal::I)),
              "lock [0,2)=xi on 9426");
        auto r2 = ctx.t9Revision();
        check(ctx.lockT9Syllable(r2, 2, 4,
                                 PinyinSyllable(PinyinInitial::Zero, PinyinFinal::AN)),
              "lock [2,4)=an on 9426");
        check(ctx.sentence() == "西安", "locked xi+an -> 西安");
    }
    std::cout << "[PASS] Test 4 & 5: hard syllable locking & revision guard\n";

    // Test 6: Repeated lock/unlock matches fresh full recomputation bit-for-bit
    {
        const std::string digits = "9426426"; // xian'hao / xi'an'hao
        PinyinContext fresh(&ime);
        fresh.setUseT9(true);
        fresh.type(digits);
        const std::string freshSent = fresh.sentence();
        const auto freshTop5 = topK(fresh, 5);

        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        for (char c : digits) {
            ctx.type(std::string(1, c));
        }
        for (int round = 0; round < 3; ++round) {
            auto r = ctx.t9Revision();
            check(ctx.lockT9Syllable(r, 0, 2,
                                     PinyinSyllable(PinyinInitial::X, PinyinFinal::I)),
                  "round lock");
            check(ctx.unlockLastT9Syllable(), "round unlock");
            check(ctx.sentence() == freshSent, "unlocked sentence matches fresh");
            check(topK(ctx, 5) == freshTop5, "unlocked top5 matches fresh");
        }
    }
    std::cout << "[PASS] Test 6: lock/unlock cache consistency\n";

    // Test 7: Same-digits cache aliasing (first 64 locked to mi, second 64 unlocked allows ni)
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("6464");
        auto r = ctx.t9Revision();
        check(ctx.lockT9Syllable(r, 0, 2,
                                 PinyinSyllable(PinyinInitial::M, PinyinFinal::I)),
              "lock first 64=mi");
        auto optsSecond = ctx.t9SyllableOptions();
        bool hasNi = false;
        for (const auto &o : optsSecond) {
            if (o.begin == 2 && o.end == 4 && o.display == "ni") {
                hasNi = true;
            }
        }
        check(hasNi, "second 64 still offers ni");
        // Verify candidate with mi + ni (e.g. 迷你) exists in candidates!
        bool hasMini = false;
        for (const auto &c : ctx.candidates()) {
            if (c.toString() == "迷你") {
                hasMini = true;
                break;
            }
        }
        check(hasMini, "6464 with first 64=mi must still match 迷你 (mi'ni) without cache aliasing");
    }
    std::cout << "[PASS] Test 7: same-digits cache aliasing safety\n";

    // Test 8: T9 Backspace priority state machine
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        auto r = ctx.t9Revision();
        check(ctx.lockT9Syllable(r, 0, 2,
                                 PinyinSyllable(PinyinInitial::N, PinyinFinal::I)),
              "lock ni");
        // Unlocked tail is "426" (3 digits): 3 backspaces delete digits, keeping lock
        check(ctx.t9Backspace() && ctx.userInput() == "6442" && ctx.t9Locks().size() == 1,
              "bs1 deletes 6");
        check(ctx.t9Backspace() && ctx.userInput() == "644" && ctx.t9Locks().size() == 1,
              "bs2 deletes 2");
        check(ctx.t9Backspace() && ctx.userInput() == "64" && ctx.t9Locks().size() == 1,
              "bs3 deletes 4");
        // Next backspace unlocks [0,2)=ni without deleting digits
        check(ctx.t9Backspace() && ctx.userInput() == "64" && ctx.t9Locks().empty(),
              "bs4 unlocks ni");
        // Next 2 backspaces delete digits to empty
        check(ctx.t9Backspace() && ctx.userInput() == "6", "bs5 deletes 4");
        check(ctx.t9Backspace() && ctx.empty(), "bs6 deletes 6 -> empty");
        check(!ctx.t9Backspace(), "bs7 on empty returns false");

        // Selected word undo priority
        ctx.type("64426");
        ctx.select(0); // selects 你好 -> fully selected
        check(ctx.selected(), "fully selected");
        check(ctx.t9Backspace() && !ctx.selected() && ctx.userInput() == "64426",
              "t9Backspace cancels selected segment");
    }
    std::cout << "[PASS] Test 8: T9 backspace priority state machine\n";

    // Test 9: T9 Preedit & span mapping
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        auto preedit = ctx.preedit();
        auto spans = ctx.t9PreeditSpans();
        check(preedit == "ni hao", "T9 preedit == 'ni hao'");
        check(spans.size() == 2, "2 spans");
        check(spans[0].inputBegin == 0 && spans[0].inputEnd == 2, "span0 input [0,2)");
        check(spans[1].inputBegin == 2 && spans[1].inputEnd == 5, "span1 input [2,5)");
        check(preedit.substr(spans[0].preeditBegin, spans[0].preeditEnd - spans[0].preeditBegin) == "ni",
              "span0 text ni");
        check(preedit.substr(spans[1].preeditBegin, spans[1].preeditEnd - spans[1].preeditBegin) == "hao",
              "span1 text hao");

        // Regression: short partial/abbrev input "982" (3 keys) must never auto-expand
        // preedit beyond 3 typed letters (e.g. must not display "zu cheng").
        ctx.clear();
        ctx.type("982");
        auto p982 = ctx.preedit();
        size_t nonSpaceLetters = 0;
        for (char ch : p982) {
            if (ch != ' ') {
                ++nonSpaceLetters;
            }
        }
        check(nonSpaceLetters <= 3, "T9 preedit for '982' does not exceed 3 typed letters");
        auto s982 = ctx.t9PreeditSpans();
        for (const auto &sp : s982) {
            check((sp.preeditEnd - sp.preeditBegin) <= (sp.inputEnd - sp.inputBegin),
                  "Each T9 preedit span stays <= its input digit count");
        }
    }
    std::cout << "[PASS] Test 9: T9 preedit & spans\n";

    // Test 10: Shared user learning between T9 and QWERTY
    {
        ime.dict()->addWord(PinyinDictionary::UserDict, "ce'shi'xin'ci", "测试新词", 0.0F);
        PinyinContext t9Ctx(&ime);
        t9Ctx.setUseT9(true);
        t9Ctx.type(PinyinEncoder::pinyinToT9Digits("ceshixinci"));
        bool foundInT9 = false;
        for (const auto &c : t9Ctx.candidates()) {
            if (c.toString() == "测试新词") {
                foundInT9 = true;
                break;
            }
        }
        check(foundInT9, "user dict word immediately visible in T9");

        PinyinContext qwCtx(&ime);
        qwCtx.type("ceshixinci");
        bool foundInQw = false;
        for (const auto &c : qwCtx.candidates()) {
            if (c.toString() == "测试新词") {
                foundInQw = true;
                break;
            }
        }
        check(foundInQw, "user dict word shared with QWERTY");
    }
    std::cout << "[PASS] Test 10: 26/9 shared user dictionary\n";

    // Test 11: T9 semantic fuzzy pinyin
    {
        ime.setFuzzyFlags(PinyinFuzzyFlag::L_N);
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("54426"); // li'hao (54=li/ji/ki, with L_N fuzzy -> ni'hao)
        bool hasNihao = false;
        for (const auto &c : ctx.candidates()) {
            if (c.toString() == "你好") {
                hasNihao = true;
                break;
            }
        }
        check(hasNihao, "T9 L_N fuzzy matches 你好 from 54426");
        ime.setFuzzyFlags(PinyinFuzzyFlag::None);
    }
    std::cout << "[PASS] Test 11: T9 semantic fuzzy pinyin\n";

    // Test 12: Tail partial penalty preserves complete sentences & mid-typing completions
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("7869247445437426"); // suo'zai'shi'jie'qian
        std::cout << "  complete tail check 1: " << ctx.sentence() << "\n";
        check(ctx.sentence() == "所在世界前", "complete tail 所在世界前 not hijacked by 世界上");

        ctx.clear();
        ctx.type("28744287485426"); // bu'shi'bu'shu'lian
        std::cout << "  complete tail check 2: " << ctx.sentence() << "\n";
        check(ctx.sentence() == "不是不熟练", "complete tail 不是不熟练 not hijacked by 不是不数量");

        ctx.clear();
        ctx.type("9466"); // 94'66 (yi'mo/zi'mo) is complete, while 9466 is also prefix of zhong (94664)
        bool hasZhong = false;
        for (const auto &c : ctx.candidatesToCursor()) {
            if (c.toString() == "中") {
                hasZhong = true;
                break;
            }
        }
        std::cout << "  mid-typing 9466 top1=" << ctx.sentence()
                  << " hasZhong=" << hasZhong << "\n";
        check(hasZhong, "mid-typing 9466 still includes 中 as tail-prefix candidate");

        ctx.clear();
        ctx.type("9482"); // zhu'a / zhua / prefix of zhuan/zhuang
        auto top5Zhua = topK(ctx, 5);
        std::cout << "  mid-typing 9482 top1=" << (top5Zhua.empty() ? "" : top5Zhua[0]) << "\n";
        check(!top5Zhua.empty(), "mid-typing 9482 produces candidates");

        ctx.clear();
        ctx.type("237"); // mid-typing ce's... (also matches abbrev c'er = 从而)
        bool hasCeshi = false;
        for (const auto &c : ctx.candidatesToCursor()) {
            if (c.toString() == "测试") {
                hasCeshi = true;
                break;
            }
        }
        std::cout << "  mid-typing 237 top1=" << ctx.sentence()
                  << " hasCeshi=" << hasCeshi << "\n";
        check(hasCeshi, "mid-typing 237 includes 测试 in candidates");
    }
    std::cout << "[PASS] Test 12: tail partial penalty balance\n";

    // Test 13: Short abbreviated pinyin (2-6 keys)
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        auto dumpAbbrev = [&](const char *digits, const char *target) {
            ctx.clear();
            ctx.type(digits);
            bool found = false;
            std::cout << "  abbrev " << digits << " (target=" << target << ") top5:";
            size_t idx = 0;
            for (const auto &c : ctx.candidatesToCursor()) {
                if (idx < 5) {
                    std::cout << " [" << c.toString() << ":" << c.score() << "]";
                }
                if (c.toString() == target) {
                    found = true;
                }
                ++idx;
            }
            std::cout << " found=" << found << " (totalCands=" << idx << ")\n";
            return found;
        };
        bool ok1 = dumpAbbrev("947694", "中国人民银行");
        bool ok2 = dumpAbbrev("2539", "北京大学");
        bool ok3 = dumpAbbrev("9476", "中国人民");
        bool ok4 = dumpAbbrev("444", "哈哈哈");
        bool ok5 = dumpAbbrev("4444", "哈哈哈哈");
        check(ok1, "947694 (zgrmyh) matches 中国人民银行");
        check(ok2, "2539 (bjdx) matches 北京大学");
        check(ok3, "9476 (zgrm) matches 中国人民");
        check(ok4, "444 (hhh) matches 哈哈哈");
        check(ok5, "4444 (hhhh) matches 哈哈哈哈");

        // Verify 444 exposes single-letter initial options ('g', 'h') and locking 'h' works.
        ctx.clear();
        ctx.type("444");
        auto opts444 = ctx.t9SyllableOptions();
        bool hasH = false;
        T9SyllableOption optH{};
        for (const auto &o : opts444) {
            if (o.display == "h") {
                hasH = true;
                optH = o;
            }
        }
        check(hasH, "444 left column exposes initial option 'h' instead of empty");
        check(ctx.lockT9Syllable(ctx.t9Revision(), optH.begin, optH.end, optH.syllable),
              "locking initial 'h' on 444 succeeds");
        check(ctx.sentence() == "哈哈哈", "locking 'h' on 444 promotes 哈哈哈 to top1");
    }
    std::cout << "[PASS] Test 13: short abbreviated pinyin\n";

    // Test 14: Deterministic forward/backspace/fresh consistency on tie-score prefixes
    {
        for (const std::string &seq : {std::string("94269247449664"),
                                       std::string("829349269664487464586")}) {
            PinyinContext ctx(&ime);
            ctx.setUseT9(true);
            std::vector<std::string> fwd(seq.size());
            for (size_t i = 0; i < seq.size(); ++i) {
                ctx.type(seq.substr(i, 1));
                fwd[i] = ctx.sentence();
            }
            for (size_t i = seq.size(); i-- > 0;) {
                ctx.backspace();
                if (i > 0) {
                    PinyinContext fresh(&ime);
                    fresh.setUseT9(true);
                    fresh.type(seq.substr(0, i));
                    check(ctx.sentence() == fwd[i - 1], "backspace matches forward");
                    check(ctx.sentence() == fresh.sentence(), "backspace matches fresh");
                }
            }
        }
    }
    std::cout << "[PASS] Test 14: deterministic forward/backspace/fresh consistency\n";

    // Test 15: Tight maxPositionsPerPath (< 32) never triggers size_t underflow
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        T9Options tight = ctx.t9Options();
        tight.maxPositionsPerPath = 16;
        ctx.setT9Options(tight);
        ctx.type("9426924744");
        check(!ctx.candidates().empty(), "tight maxPositionsPerPath=16 produces candidates safely");
        ctx.setT9Options(T9Options{});
    }
    std::cout << "[PASS] Test 15: tight maxPositionsPerPath underflow guard\n";

    // Test 16: selectCustom rejects zero length and out-of-range length
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        bool threwZero = false;
        try {
            ctx.selectCustom(0, "x");
        } catch (const std::out_of_range &) {
            threwZero = true;
        }
        check(threwZero, "selectCustom(0, ...) throws std::out_of_range");
        bool threwOverflow = false;
        try {
            ctx.selectCustom(99, "x");
        } catch (const std::out_of_range &) {
            threwOverflow = true;
        }
        check(threwOverflow, "selectCustom(99, ...) throws std::out_of_range");
    }
    std::cout << "[PASS] Test 16: selectCustom length bounds validation\n";

    // Test 17: setFuzzyFlags no-op does not wipe composing context
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        auto before = ctx.sentence();
        ime.setFuzzyFlags(ime.fuzzyFlags());
        check(ctx.userInput() == "64426" && ctx.sentence() == before,
              "setting identical fuzzyFlags preserves active composing context");
    }
    std::cout << "[PASS] Test 17: setFuzzyFlags no-op preserves context\n";

    // Test 18: 6<->7 boundary cache preservation & cursor-targeted lock backspace
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64426");
        auto opts1 = ctx.t9SyllableOptions();
        T9SyllableOption niOpt{};
        bool foundNi = false;
        for (const auto &o : opts1) {
            if (o.display == "ni") {
                niOpt = o;
                foundNi = true;
                break;
            }
        }
        check(foundNi, "found ni lock option");
        check(ctx.lockT9Syllable(ctx.t9Revision(), niOpt.begin, niOpt.end, niOpt.syllable),
              "lock ni succeeded");
        auto opts2 = ctx.t9SyllableOptions();
        T9SyllableOption haoOpt{};
        bool foundHao = false;
        for (const auto &o : opts2) {
            if (o.display == "hao") {
                haoOpt = o;
                foundHao = true;
                break;
            }
        }
        check(foundHao, "found hao lock option");
        check(ctx.lockT9Syllable(ctx.t9Revision(), haoOpt.begin, haoOpt.end, haoOpt.syllable),
              "lock hao succeeded");
        check(ctx.t9Locks().size() == 2, "two locks active");
        // Move cursor to boundary of first lock (index 2) and backspace -> unlocks first lock (ni), keeps second (hao)
        ctx.setCursor(2);
        check(ctx.t9Backspace(), "t9Backspace at first lock boundary succeeds");
        check(ctx.t9Locks().size() == 1 && ctx.t9Locks()[0].begin == 2,
              "t9Backspace unlocked targeted first lock while preserving second lock");

        // Cross 6<->7 boundary forward and backward and check match against fresh
        PinyinContext boundaryCtx(&ime);
        boundaryCtx.setUseT9(true);
        boundaryCtx.type("942692");
        auto at6 = boundaryCtx.sentence();
        boundaryCtx.type("4");
        boundaryCtx.backspace();
        PinyinContext fresh6(&ime);
        fresh6.setUseT9(true);
        fresh6.type("942692");
        check(boundaryCtx.sentence() == at6 && boundaryCtx.sentence() == fresh6.sentence(),
              "6<->7 boundary backspace with preserved caches matches forward and fresh");
    }
    std::cout << "[PASS] Test 18: 6<->7 cache preservation & cursor-targeted lock backspace\n";

    // Test 19: t9Frontier advances across leading locks and separators
    {
        PinyinContext ctx(&ime);
        ctx.setUseT9(true);
        ctx.type("64'426");
        check(ctx.t9Frontier() == 0, "initial t9Frontier starts at 0");
        auto opts = ctx.t9SyllableOptions();
        T9SyllableOption niOpt{};
        bool foundNi = false;
        for (const auto &o : opts) {
            if (o.display == "ni") {
                niOpt = o;
                foundNi = true;
                break;
            }
        }
        check(foundNi, "found ni option before separator");
        check(ctx.lockT9Syllable(ctx.t9Revision(), niOpt.begin, niOpt.end,
                                 niOpt.syllable),
              "lock ni before separator");
        check(ctx.t9Frontier() == 3,
              "t9Frontier skips locked ni (0..2) and separator (2)");
    }
    std::cout << "[PASS] Test 19: t9Frontier lock and separator advancement\n";

    // Test 20: Transient surrounding KenLM context biases T9 first-word ranking
    {
        PinyinContext ctxA(&ime);
        ctxA.setUseT9(true);
        ctxA.setContextWords({"非常"});
        ctxA.type("426"); // hao / gao / gan / han
        auto withFeichang = ctxA.sentence();

        PinyinContext ctxB(&ime);
        ctxB.setUseT9(true);
        ctxB.setContextWords({"温度"});
        ctxB.type("426"); // hao / gao / gan / han
        auto withWendu = ctxB.sentence();

        check(!withFeichang.empty() && !withWendu.empty(),
              "context-primed T9 decoding produces valid candidates");
        check(withFeichang != withWendu,
              ("surrounding context changes T9 top1 on '426' (非常->" +
               withFeichang + ", 温度->" + withWendu + ")").c_str());
        check(withFeichang == "好" && withWendu == "高",
              ("expected 非常->好 and 温度->高 on '426' (got: 非常->" +
               withFeichang + ", 温度->" + withWendu + ")").c_str());
        ctxA.clearContextWords();
        check(ctxA.contextWords().empty(), "clearContextWords clears transient state");
    }
    std::cout << "[PASS] Test 20: Surrounding KenLM context T9 first-word biasing\n";

    std::cout << "\nALL 20 T9 UNIT TESTS PASSED!\n";
    return 0;
}
