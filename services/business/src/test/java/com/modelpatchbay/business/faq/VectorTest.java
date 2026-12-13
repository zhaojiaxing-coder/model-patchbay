package com.modelpatchbay.business.faq;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties={"spring.datasource.url=${KB_TEST_URL}", "KB_ENABLED=true"})
@EnabledIfEnvironmentVariable(named="KB_TEST_URL",matches="jdbc:postgresql:.+")
class VectorTest {
    @Autowired Knowledge kb;
    @Test void duplicateBuildAndStalePublication() {
        String id = kb.submit("demo");
        assertThat(kb.submit("demo")).isEqualTo(id);
        kb.build(id,0);
        kb.build(id,0);
        kb.refresh();
        String before = kb.active();
        kb.activate(id, before);
        assertThat(kb.compare("收件人地址修改").version()).isEqualTo(id);
        assertThat(kb.compare("收件人地址修改").vector()).isNotEmpty();
        assertThatThrownBy(() -> kb.activate(id, "stale")).isInstanceOf(RuntimeException.class);
        assertThat(kb.active()).isEqualTo(id);
    }
}
