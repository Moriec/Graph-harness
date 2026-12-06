package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.graphharness.llm.LlmSettings;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class ProjectConnectionGrantTest {
    @TempDir Path temp;

    @Test
    void requiresAnExplicitOwnerDecisionAndPersistsOnlyTheApprovedProjectAndConnection() {
        var file = temp.resolve("kernel.sqlite");
        var store = new KernelStore(file);
        var project = store.openPersonal();
        var llm = mock(LlmSettings.class);
        when(llm.hasAvailableConnection("owner-route")).thenReturn(true);
        var ref = new PresetModels.Reference("agent", "connection", "owner-route");
        var beans = new StaticListableBeanFactory();
        beans.addBean("kernelStore", store);
        var access = new ProjectPresetReferenceAccess(llm, null, "", beans.getBeanProvider(KernelStore.class));
        assertThat(access.canUse(project, ref)).isFalse();
        assertThatThrownBy(() -> access.grant(project.id(), "owner-route", false)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> access.grant(project.id(), "missing", true)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> access.grant("unknown", "owner-route", true)).isInstanceOf(KernelProblem.class);
        access.grant(project.id(), "owner-route", true);
        access.grant(project.id(), "owner-route", true);
        beans.addBean("kernelStore", new KernelStore(file));
        assertThat(access.canUse(project, ref)).isTrue();
        assertThat(access.canUse(new KernelModels.Project("foreign", "repository", null, null), ref)).isFalse();
        var managed = new ProjectPresetReferenceAccess(llm, null, temp.resolve("host.json").toString(),
            beans.getBeanProvider(KernelStore.class));
        assertThat(managed.canUse(project, ref)).isFalse();
        assertThatThrownBy(() -> managed.grant(project.id(), "owner-route", true))
            .isInstanceOfSatisfying(KernelProblem.class, e -> assertThat(e.code).isEqualTo("preset_grants_managed"));
        when(llm.hasAvailableConnection("owner-route")).thenReturn(false);
        assertThat(access.canUse(project, ref)).isFalse();
    }
}
