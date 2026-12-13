package com.modelpatchbay.business.faq;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeTest {
    @Test void reciprocalRanksOnlyCountEachDocumentOncePerChannel() {
        assertThat(Knowledge.fuse(List.of("a","b","b"), List.of("b","c"), 60))
                .containsExactly("b","a","c");
        assertThat(Knowledge.fuse(List.of(), List.of(), 60)).isEmpty();
    }
}
