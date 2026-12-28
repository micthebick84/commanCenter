package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.QuestionAttachmentRepository;
import com.hamonsoft.netismaker.repository.TaskAnalysisRepository;
import com.hamonsoft.netismaker.repository.TaskAttachmentRepository;
import com.hamonsoft.netismaker.repository.TaskDesignRepository;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.TaskStageUsageRepository;
import com.hamonsoft.netismaker.repository.TaskStatusHistoryRepository;
import com.hamonsoft.netismaker.service.render.RenderTargetPolicy;
import com.hamonsoft.netismaker.workrecord.WorkRecordLocks;
import com.hamonsoft.netismaker.workrecord.WorkRecordRemoval;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 직접 작업 카드를 지울 때 — 수신과 서로 기다리지 않게 잠그는 차례와, 기록을 정리하는 때. */
class TaskServiceDeleteDirectWorkTest {

    private final TaskRepository tasks = mock(TaskRepository.class);
    private final TaskStatusHistoryRepository history = mock(TaskStatusHistoryRepository.class);
    private final WorkRecordLocks locks = mock(WorkRecordLocks.class);
    private final WorkRecordRemoval removal = mock(WorkRecordRemoval.class);
    private TaskService service;

    @BeforeEach
    void setUp() {
        service = new TaskService(tasks, mock(TaskAnalysisRepository.class), mock(TaskDesignRepository.class), history,
                mock(McpCatalogService.class), mock(RepoCatalogService.class), new ObjectMapper(),
                mock(InterviewService.class), mock(TaskAttachmentRepository.class), mock(AttachmentStorage.class),
                mock(TaskStageUsageRepository.class), mock(DbConnectionService.class), mock(TikaExtractionService.class),
                mock(RenderTargetPolicy.class), mock(ApplicationEventPublisher.class),
                mock(QuestionAttachmentRepository.class), 200);
        service.setWorkRecordLocks(locks);
        service.setWorkRecordRemoval(removal);
    }

    @Test
    void 직접_작업은_주인을_먼저_잠그고_지운_뒤에_기록을_정리한다() {
        Task task = found(Task.createDirectWork(1L, "shop", "acme/shop", "https://git.example.com/acme/shop.git", "main",
                "직접 작업", "직접 작업 기록입니다.", "user1", TaskStatus.IMPLEMENTING, OffsetDateTime.now()));

        service.softDelete(42L, "user1", false);

        assertThat(task.getDeletedAt()).isNotNull();
        InOrder order = inOrder(locks, tasks, history, removal);
        order.verify(locks).lockOwnerOf(42L);
        order.verify(tasks).findActiveByIdForUpdate(42L);
        order.verify(history).save(any());
        order.verify(removal).removeByUser(task, task.getDeletedAt());
    }

    @Test
    void 남의_직접_작업이면_기록도_그대로_둔다() {
        Task task = found(Task.createDirectWork(1L, "shop", "acme/shop", "https://git.example.com/acme/shop.git", "main",
                "직접 작업", "직접 작업 기록입니다.", "user1", TaskStatus.IMPLEMENTING, OffsetDateTime.now()));

        assertThatThrownBy(() -> service.softDelete(42L, "user2", false)).isInstanceOf(TaskException.class);

        assertThat(task.getDeletedAt()).isNull();
        verifyNoInteractions(removal);
    }

    @Test
    void 보통_작업에는_정리할_기록이_없다() {
        Task task = found(Task.create("acme/shop", "main", "보통 작업", "d", "user1", 3, List.of(), "claude-opus-5-5", "high"));

        service.softDelete(42L, "user1", false);

        assertThat(task.getDeletedAt()).isNotNull();
        verify(history).save(any());
        verifyNoInteractions(removal);
    }

    private Task found(Task task) {
        ReflectionTestUtils.setField(task, "id", 42L);
        when(tasks.findActiveByIdForUpdate(42L)).thenReturn(Optional.of(task));
        return task;
    }
}
