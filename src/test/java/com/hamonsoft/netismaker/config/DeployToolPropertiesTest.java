package com.hamonsoft.netismaker.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeployToolPropertiesTest {

    private static DeployToolProperties bind(Map<String, String> src) {
        return new Binder(new MapConfigurationPropertySource(src))
                .bindOrCreate("app.question.deploy-tool", DeployToolProperties.class);
    }

    private static DeployToolProperties fromYml(Map<String, Object> env) throws Exception {
        StandardEnvironment e = new StandardEnvironment();
        for (PropertySource<?> ps : new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"))) {
            e.getPropertySources().addLast(ps);
        }
        e.getPropertySources().addFirst(new MapPropertySource("t", env));
        return Binder.get(e).bind("app.question.deploy-tool", DeployToolProperties.class).get();
    }

    @Test
    void 값이_없으면_기본값() {
        DeployToolProperties p = bind(Map.of());
        assertThat(p.enabled()).isTrue();
        assertThat(p.publicHost()).isEqualTo("localhost");
        assertThat(p.maxConcurrent()).isEqualTo(4);
    }

    @Test
    void 환경변수_이름으로_yml이_바인딩된다() throws Exception {
        DeployToolProperties p = fromYml(Map.of("APP_QUESTION_DEPLOY_TOOL_ENABLED", "false", "DEPLOY_PUBLIC_HOST", "apps.example"));
        assertThat(p.enabled()).isFalse();
        assertThat(p.publicHost()).isEqualTo("apps.example");
        assertThat(p.maxConcurrent()).isEqualTo(4);
    }

    @Test
    void yml_기본값은_코드_기본값과_같다() throws Exception {
        assertThat(fromYml(Map.of("APP_QUESTION_DEPLOY_TOOL_ENABLED", "true", "DEPLOY_PUBLIC_HOST", "localhost")))
                .isEqualTo(bind(Map.of()));
    }

    @Test
    void 동시_실행이_1_미만이면_기동_실패() {
        for (String v : new String[]{"0", "-1"}) {
            assertThatThrownBy(() -> bind(Map.of("app.question.deploy-tool.max-concurrent", v)))
                    .isInstanceOf(BindException.class)
                    .rootCause()
                    .hasMessage("app.question.deploy-tool.max-concurrent는 1 이상이어야 합니다");
        }
    }
}
