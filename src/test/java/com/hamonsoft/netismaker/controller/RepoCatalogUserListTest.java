package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.RepoCatalogDto;
import com.hamonsoft.netismaker.entity.DeployConfig;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.service.ClosePatchProperties;
import com.hamonsoft.netismaker.service.RepoCatalogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** 일반 사용자 목록에서 관리자용 설정 값이 빠지고 나머지는 그대로인지. DB 없이 돈다. */
class RepoCatalogUserListTest {

    private static final Set<String> ADMIN_SETTINGS = Set.of("prebuildCommand", "routeHint", "deployConfig");

    private RepoCatalogController controller;
    private RepoCatalogDto.View full;

    @BeforeEach
    void setUp() {
        RepoCatalogEntry e = RepoCatalogEntry.create("가", "https://github.com/o/a.git", "github", "o/a",
                "main", "설명", "admin");
        e.setArtifactEnabled(true);
        e.setArtifactPath("target/a.war");
        e.setPrebuildEnabled(true);
        e.setPrebuildCommand("mvn -o package");
        e.setPrebuildArtifact("target/b.war");
        e.setPrebuildToolchain("corretto8");
        e.setNoteFolder("폴더");
        e.setDbScriptDir("db/scripts");
        e.setPatchEnabled(true);
        e.setRouteHint("키워드");
        e.setDeployConfig(new DeployConfig(List.of(), List.of()));
        e.setNoteFolderPerTask(true);
        full = RepoCatalogDto.View.of(e);

        RepoCatalogService service = Mockito.mock(RepoCatalogService.class);
        when(service.listEnabled()).thenReturn(List.of(e));
        when(service.listAll()).thenReturn(List.of(e));
        when(service.toView(e)).thenReturn(full);
        controller = new RepoCatalogController(service, new ClosePatchProperties(true, null));
    }

    @Test
    void 일반_목록은_관리자용_설정_값을_비우고_나머지는_그대로_준다() throws Exception {
        RepoCatalogDto.View seen = controller.listForUsers().get(0);

        for (RecordComponent c : RepoCatalogDto.View.class.getRecordComponents()) {
            Object value = c.getAccessor().invoke(seen);
            if (ADMIN_SETTINGS.contains(c.getName())) {
                assertThat(value).as(c.getName()).isNull();
            } else {
                assertThat(value).as(c.getName()).isEqualTo(c.getAccessor().invoke(full));
            }
        }
    }

    @Test
    void 관리자_목록은_모두_준다() {
        assertThat(controller.listForAdmins()).containsExactly(full);
        assertThat(full.prebuildCommand()).isEqualTo("mvn -o package");
    }
}
