package com.hamonsoft.netismaker.config;

import com.hamonsoft.netismaker.workrecord.WorkRecordProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkRecordPropertiesTest {

    private static WorkRecordProperties fromYml(Map<String, Object> env) throws Exception {
        StandardEnvironment e = new StandardEnvironment();
        // 시험을 돌리는 PC의 환경변수가 결과를 바꾸지 않게
        e.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> ps : new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"))) {
            e.getPropertySources().addLast(ps);
        }
        e.getPropertySources().addFirst(new MapPropertySource("t", env));
        return Binder.get(e).bind("app.work-record", WorkRecordProperties.class).get();
    }

    @Test
    void 값이_없으면_꺼져_있다() throws Exception {
        assertThat(new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("app.work-record", WorkRecordProperties.class).enabled()).isFalse();
        assertThat(fromYml(Map.of()).enabled()).isFalse();
    }

    @Test
    void WORK_RECORD_ENABLED_true로_켠다() throws Exception {
        assertThat(fromYml(Map.of("WORK_RECORD_ENABLED", "true")).enabled()).isTrue();
    }
}
