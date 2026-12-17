package com.modelpatchbay.business.faq;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"spring.datasource.url=${KB_TEST_URL}", "KB_ENABLED=true"})
@EnabledIfEnvironmentVariable(named = "KB_TEST_URL", matches = "jdbc:postgresql:.+")
class KnowledgePublicationTest {
    @Autowired PublishedKnowledgeIndex kb;
    @Autowired KnowledgeIndexBuilder builder;

    @Test
    void duplicateBuildAndStalePublication() {
        String id = builder.submit("demo");
        // V7 version is the digest of the original serialized corpus and model identifier.
        assertThat(id)
                .isEqualTo("642e8d16f638700de62ea0883e78feb73e9ac361e41df5e45b0ec59b383084f2");
        assertThat(builder.submit("demo")).isEqualTo(id);
        builder.build(id, 0);
        builder.build(id, 0);
        kb.refresh();
        String before = kb.active();
        kb.activate(id, before);
        assertThat(kb.compare("收件人地址修改").getVersion()).isEqualTo(id);
        assertThat(kb.compare("收件人地址修改").getVector()).isNotEmpty();
        assertThatThrownBy(() -> kb.activate(id, "stale")).isInstanceOf(RuntimeException.class);
        assertThat(kb.active()).isEqualTo(id);
    }
}
