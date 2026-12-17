package com.modelpatchbay.business.faq;

import static org.assertj.core.api.Assertions.assertThat;

import com.modelpatchbay.business.faq.model.FaqEntry;
import com.modelpatchbay.business.faq.search.LuceneFaqIndex;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.*;

class FaqServiceTest {
    private static final FaqService faq = new FaqServiceImpl();

    @AfterAll
    static void close() throws Exception {
        faq.close();
    }

    @Test
    void fullTextFindsBodyTermsMissingFromKeywordBaseline() {
        assertThat(faq.keywordSearch("应用商店", 3)).isEmpty();
        assertThat(faq.search("应用商店", 3))
                .extracting(hit -> hit.getEntry().getId())
                .contains("faq-renew");
        assertThat(faq.search("PDF下载", 3).getFirst().getEntry().getId())
                .isEqualTo("faq-invoice-download");
        assertThat(faq.search("物流单号", 3).getFirst().getEntry().getId())
                .isEqualTo("faq-shipping-track");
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
        assertThat(faq.search("ＰＤＦ 下载", 3))
                .extracting(hit -> hit.getEntry().getId())
                .contains("faq-invoice-download");
        for (String query : new String[] {"*:*", "title:* OR content:*", "你好请问怎么处理", "火星移民多少钱"}) {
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
                tasks.add(
                        executor.submit(
                                () -> {
                                    barrier.await(5, TimeUnit.SECONDS);
                                    for (int j = 0; j < 20; j++) {
                                        assertThat(
                                                        faq.search("PDF下载", 3).stream()
                                                                .map(hit -> hit.getEntry().getId())
                                                                .toList())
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
            assertThat(index.search("测试正文", 3))
                    .extracting(hit -> hit.getEntry().getId())
                    .containsExactly("a", "b");
        }
        faq.close();
        faq.close();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> faq.search("退款", 3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void paraphrasesRetrieveVersionedSourceSnapshots() {
        for (String query : new String[] {"退款多久到账？", "退钱什么时候到", "退款进度"}) {
            var evidence = faq.retrieve(query);
            assertThat(evidence.getSources())
                    .extracting(source -> source.getId())
                    .contains("faq-refund-timing");
            assertThat(evidence.getPrompt()).contains("faq-refund-timing", "2026-12-demo-v1");
            assertThat(evidence.getSources().getFirst().getContent()).isNotBlank();
        }
        assertThat(faq.retrieve("如何申请电子发票？").getSources())
                .extracting(source -> source.getId())
                .contains("faq-invoice");
        assertThat(faq.retrieve("会员自动续费怎么关闭？").getSources())
                .extracting(source -> source.getId())
                .contains("faq-renew");
    }

    @Test
    void emptyUnrelatedAndGenericQueriesHaveNoEvidence() {
        for (String query : new String[] {"", "你好", "帮我看看", "量子引力方程是什么"}) {
            var evidence = faq.retrieve(query);
            assertThat(evidence.getSources()).isEmpty();
            assertThat(evidence.getPrompt()).contains("没有检索到", "不得编造");
        }
    }

    @Test
    void rankingIsBoundedDeterministicAndDeduplicated() {
        var first = faq.retrieve("退款多久到账以及如何申请退款？");
        assertThat(first.getSources()).hasSizeLessThanOrEqualTo(3);
        assertThat(first.getSources()).doesNotHaveDuplicates();
        assertThat(faq.retrieve("退款多久到账以及如何申请退款？")).isEqualTo(first);
        assertThat(faq.search("退款", 0)).isEmpty();
        assertThat(faq.search("退款", -1)).isEmpty();
    }
}
