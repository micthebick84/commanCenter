package com.hamonsoft.netismaker.workrecord;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class BranchTasksTest {

    @ParameterizedTest
    @ValueSource(strings = {"netismaker/task-12", "x/netismaker/task-12", "netismaker/task-12-foo"})
    void 심포니_작업_브랜치에서_번호를_읽는다(String branch) {
        assertThat(BranchTasks.taskIdOf(branch)).hasValue(12);
    }

    @ParameterizedTest
    @ValueSource(strings = {"netismaker/task-12foo", "task-12", "netismaker/task-",
            "netismaker/task-99999999999999999999"})
    void 그_밖의_브랜치에는_번호가_없다(String branch) {
        assertThat(BranchTasks.taskIdOf(branch)).isEmpty();
    }
}
