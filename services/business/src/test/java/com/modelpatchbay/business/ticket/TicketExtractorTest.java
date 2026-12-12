package com.modelpatchbay.business.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import com.modelpatchbay.business.ticket.model.TicketExtraction;
import com.modelpatchbay.business.ticket.model.TicketExtractor;
import java.util.List;
import org.junit.jupiter.api.Test;

class TicketExtractorTest {

    private final TicketExtractor extractor = new TicketExtractor();

    @Test
    void extractsRefundOrderId() {
        TicketExtraction extraction = extractor.extract(
                "订单 FS20261212001 申请退款",
                "refund",
                List.of("order_id")
        );

        assertThat(extraction.isComplete()).isTrue();
        assertThat(extraction.getFields().getOrderId()).isEqualTo("FS20261212001");
        assertThat(extraction.getFields().getIssueType()).isEqualTo("refund");
    }

    @Test
    void missingOrderIdIsReported() {
        TicketExtraction extraction = extractor.extract(
                "我要退款",
                "refund",
                List.of("order_id")
        );

        assertThat(extraction.isComplete()).isFalse();
        assertThat(extraction.getMissingFields()).containsExactly("order_id");
    }

    @Test
    void bugTicketNeedsSummaryAndGetsHighPriority() {
        TicketExtraction extraction = extractor.extract(
                "App 打开就闪退，错误码 500",
                "bug",
                List.of("summary")
        );

        assertThat(extraction.isComplete()).isTrue();
        assertThat(extraction.getFields().getPriority()).isEqualTo("high");
    }
}
