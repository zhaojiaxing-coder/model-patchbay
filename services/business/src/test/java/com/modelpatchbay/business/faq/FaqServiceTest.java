package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.application.FaqService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import java.util.List;
import java.util.concurrent.*;
import com.modelpatchbay.business.domain.faq.FaqEntry;
import com.modelpatchbay.business.infrastructure.faq.LuceneFaqIndex;
import static org.assertj.core.api.Assertions.assertThat;

class FaqServiceTest {
    private final FaqService faq = new FaqService();

    @AfterEach
    void close() throws Exception { faq.close(); }

    @Test
    void fullTextFindsBodyTermsMissingFromKeywordBaseline() {
        assertThat(faq.keywordSearch("应用商店", 3)).isEmpty();
        assertThat(faq.search("应用商店", 3)).extracting(hit -> hit.getEntry().getId())
                .contains("faq-renew");
        assertThat(faq.search("PDF下载", 3).getFirst().getEntry().getId()).isEqualTo("faq-invoice-download");
        assertThat(faq.search("物流单号", 3).getFirst().getEntry().getId()).isEqualTo("faq-shipping-track");
    }

    @Test
    void expandedCorpusRanksSpecificQuestionsAheadOfGeneralPolicies() {
        assertThat(faq.search("发票抬头写错了怎么修改", 3).getFirst().getEntry().getId())
                .isEqualTo("faq-invoice-correction");
        assertThat(faq.search("退款多久到账", 3).getFirst().getEntry().getId())
                .isEqualTo("faq-refund-timing");
        assertThat(faq.search("修改收货地址", 3).getFirst().getEntry().getId())
                .isEqualTo("faq-shipping-address");
    }

    @Test
    void normalizesWidthAndDoesNotInterpretQuerySyntax() {
        assertThat(faq.search("ＰＤＦ 下载", 3)).extracting(hit -> hit.getEntry().getId())
                .contains("faq-invoice-download");
        for (String query : new String[]{"*:*", "title:* OR content:*", "你好请问怎么处理", "火星移民多少钱"}) {
            assertThat(faq.search(query, 3)).as(query).isEmpty();
        }
        assertThat(faq.search("退款多久到账".repeat(2000), 100)).hasSizeLessThanOrEqualTo(3);
    }

    @Test
    void simultaneousReadersSeeTheSameSnapshot() throws Exception {
        var expected = faq.search("PDF下载", 3).stream().map(hit -> hit.getEntry().getId()).toList();
        var barrier = new CyclicBarrier(4);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var tasks = new java.util.ArrayList<Future<List<String>>>();
            for (int i = 0; i < 4; i++) {
                tasks.add(executor.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    for (int j = 0; j < 20; j++) {
                        assertThat(faq.search("PDF下载", 3).stream().map(hit -> hit.getEntry().getId()).toList())
                                .isEqualTo(expected);
                    }
                    return expected;
                }));
            }
            for (var task : tasks) assertThat(task.get(10, TimeUnit.SECONDS)).isEqualTo(expected);
        }
    }

    @Test
    void tiesUseIdsAndCloseIsIdempotent() throws Exception {
        var a = new FaqEntry("a", "相同标题", "测试正文", "测试", "v1");
        var b = new FaqEntry("b", "相同标题", "测试正文", "测试", "v1");
        try (var index = new LuceneFaqIndex(List.of(b, a))) {
            assertThat(index.search("测试正文", 3)).extracting(hit -> hit.getEntry().getId())
                    .containsExactly("a", "b");
        }
        faq.close();
        faq.close();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> faq.search("退款", 3))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
    }

    @Test
    void paraphrasesRetrieveVersionedSourceSnapshots() {
        for (String query : new String[]{"退款多久到账？", "退钱什么时候到", "退款进度"}) {
            var evidence = faq.retrieve(query);
            assertThat(evidence.sources()).extracting(source -> source.id()).contains("faq-refund-timing");
            assertThat(evidence.prompt()).contains("faq-refund-timing", "2026-12-demo-v1");
            assertThat(evidence.sources().getFirst().content()).isNotBlank();
        }
        assertThat(faq.retrieve("如何申请电子发票？").sources()).extracting(source -> source.id())
                .contains("faq-invoice");
        assertThat(faq.retrieve("会员自动续费怎么关闭？").sources()).extracting(source -> source.id())
                .contains("faq-renew");
    }

    @Test
    void emptyUnrelatedAndGenericQueriesHaveNoEvidence() {
        for (String query : new String[]{"", "你好", "帮我看看", "量子引力方程是什么"}) {
            var evidence = faq.retrieve(query);
            assertThat(evidence.sources()).isEmpty();
            assertThat(evidence.prompt()).contains("没有检索到", "不得编造");
        }
    }

    @Test
    void rankingIsBoundedDeterministicAndDeduplicated() {
        var first = faq.retrieve("退款多久到账以及如何申请退款？");
        assertThat(first.sources()).hasSizeLessThanOrEqualTo(3);
        assertThat(first.sources()).doesNotHaveDuplicates();
        assertThat(faq.retrieve("退款多久到账以及如何申请退款？")).isEqualTo(first);
        assertThat(faq.search("退款", 0)).isEmpty();
        assertThat(faq.search("退款", -1)).isEmpty();
    }
}
