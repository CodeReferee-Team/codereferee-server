package com.codereferee.codereferee_server.infrastructure.redis;

import com.codereferee.codereferee_server.domain.validation.AgentStep;
import com.codereferee.codereferee_server.domain.validation.ChaosOptions;
import com.codereferee.codereferee_server.domain.validation.TaskStatus;
import com.codereferee.codereferee_server.domain.validation.TaskStatusHistoryRepository;
import com.codereferee.codereferee_server.domain.validation.TaskStatusRepository;
import com.codereferee.codereferee_server.infrastructure.metrics.PipelineMetrics;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ResultQueueConsumerTest {

    @Test
    void configurationCandidatesSurviveResultDeserializationAndPersistence() {
        when(taskStatusRepository.findById("needs-selection")).thenReturn(Optional.of(queued("needs-selection")));
        List<Map<String, Object>> candidates = List.of(Map.of(
                "service", "api",
                "buildContext", "backend",
                "recommended", true
        ));

        consumer.process(Map.of(
                "request_id", "needs-selection",
                "status", "error",
                "configuration_candidates", candidates
        ));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        assertThat(captor.getValue().aiReports()).containsEntry("configuration_candidates", candidates);
    }

    @Test
    void refinementRoundsSurviveResultDeserializationAndPersistence() {
        when(taskStatusRepository.findById("refined")).thenReturn(Optional.of(queued("refined")));
        List<Map<String, Object>> rounds = List.of(
                Map.of("round", 1, "patch_repository", "backend", "after_judge_status", "Fail"),
                Map.of("round", 2, "patch_repository", "main", "after_judge_status", "Pass"));

        consumer.process(Map.of("request_id", "refined", "status", "fail", "refine_rounds", rounds));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        TaskStatus saved = captor.getValue();
        assertThat(saved.aiReports()).containsEntry("refine_rounds", rounds);
        assertThat(saved.currentAgent()).isEqualTo(AgentStep.FAILED);
        verify(historyRepository).upsert(saved);
    }

    private final TaskStatusRepository taskStatusRepository = mock(TaskStatusRepository.class);
    private final TaskStatusHistoryRepository historyRepository = mock(TaskStatusHistoryRepository.class);
    private final PipelineMetrics pipelineMetrics = new PipelineMetrics(new SimpleMeterRegistry());
    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final ResultQueueConsumer consumer = new ResultQueueConsumer(
            mock(org.springframework.data.redis.core.RedisTemplate.class),
            taskStatusRepository, historyRepository, pipelineMetrics, objectMapper,
            mock(com.codereferee.codereferee_server.application.report.ReportDeliveryService.class));

    private TaskStatus queued(String taskId) {
        return new TaskStatus(taskId, AgentStep.JUDGING, false, 0, null,
                LocalDateTime.of(2026, 8, 3, 11, 55), LocalDateTime.of(2026, 8, 3, 12, 0),
                "https://github.com/phdcoco/QuickByte_Demo", "main", "d1c5c5e",
                null, ChaosOptions.NONE, null);
    }

    @Test
    void successMessageMapsToPassed() {
        when(taskStatusRepository.findById("t1")).thenReturn(Optional.of(queued("t1")));

        consumer.process(Map.of(
                "request_id", "t1",
                "status", "success",
                "judge_report", Map.of("verdict", "pass")
        ));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        TaskStatus saved = captor.getValue();

        assertThat(saved.currentAgent()).isEqualTo(AgentStep.PASSED);
        assertThat(saved.executable()).isTrue();
        assertThat(saved.errorMessage()).isNull();
        assertThat(saved.aiReports()).containsKey("judge_report");
        verify(historyRepository).upsert(saved);
    }

    @Test
    void failMessageMapsToFailed() {
        when(taskStatusRepository.findById("t2")).thenReturn(Optional.of(queued("t2")));

        consumer.process(Map.of(
                "request_id", "t2",
                "status", "fail",
                "critic_feedback", Map.of("cause", "smoke test failed")
        ));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        TaskStatus saved = captor.getValue();

        assertThat(saved.currentAgent()).isEqualTo(AgentStep.FAILED);
        assertThat(saved.executable()).isFalse();
        assertThat(saved.errorMessage()).contains("fail");
        assertThat(saved.aiReports()).containsKey("critic_feedback");
    }

    @Test
    void infraErrorMapsToErrorNotFailed() {
        when(taskStatusRepository.findById("t3")).thenReturn(Optional.of(queued("t3")));

        consumer.process(Map.of(
                "request_id", "t3",
                "status", "infra_error"
        ));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        TaskStatus saved = captor.getValue();

        // 인프라 오류는 코드 결함(FAILED)과 반드시 구분되어야 한다.
        assertThat(saved.currentAgent()).isEqualTo(AgentStep.ERROR);
        assertThat(saved.errorMessage()).contains("판정 불가");
    }
    @Test
    void progressEventUpdatesStepAndRound() {
        when(taskStatusRepository.findById("t4")).thenReturn(Optional.of(queued("t4")));

        consumer.process(Map.of(
                "type", "progress",
                "request_id", "t4",
                "step", "REFINING",
                "round", 2,
                "max_rounds", 3
        ));

        ArgumentCaptor<TaskStatus> captor = ArgumentCaptor.forClass(TaskStatus.class);
        verify(taskStatusRepository).save(captor.capture());
        TaskStatus saved = captor.getValue();

        assertThat(saved.currentAgent()).isEqualTo(AgentStep.REFINING);
        assertThat(saved.iterationCount()).isEqualTo(2);
        assertThat(saved.errorMessage()).isNull();
        verify(historyRepository).upsert(saved);
    }

    @Test
    void progressAfterTerminalIsIgnored() {
        TaskStatus done = new TaskStatus("t5", AgentStep.PASSED, true, 1, null,
                LocalDateTime.of(2026, 8, 3, 11, 55), LocalDateTime.of(2026, 8, 3, 12, 0),
                "https://github.com/phdcoco/QuickByte_Demo", "main", "d1c5c5e",
                null, ChaosOptions.NONE, null);
        when(taskStatusRepository.findById("t5")).thenReturn(Optional.of(done));

        consumer.process(Map.of("type", "progress", "request_id", "t5", "step", "BASELINE"));

        // 확정된 결과는 늦게 온 progress로 되돌아가지 않는다
        verify(taskStatusRepository, never()).save(any());
        verify(historyRepository, never()).upsert(any());
    }

    @Test
    void resultAfterTerminalIsIgnored() {
        // 스위퍼가 ERROR(판정 불가)로 확정한 뒤 샌드박스 결과가 뒤늦게 도착한 상황.
        // 받아들이면 FAILED(코드 결함)로 뒤집힌다. 운영 전이 카운터에 실제로 찍혔다.
        TaskStatus swept = new TaskStatus("t7", AgentStep.ERROR, false, 0,
                "결과를 받지 못한 채 임계 시간을 초과했습니다",
                LocalDateTime.of(2026, 8, 3, 11, 55), LocalDateTime.of(2026, 8, 3, 12, 30),
                "https://github.com/phdcoco/QuickByte_Demo", "main", "d1c5c5e",
                null, ChaosOptions.NONE, null);
        when(taskStatusRepository.findById("t7")).thenReturn(Optional.of(swept));

        consumer.process(Map.of("request_id", "t7", "status", "fail"));

        verify(taskStatusRepository, never()).save(any());
        verify(historyRepository, never()).upsert(any());
    }

    @Test
    void duplicateResultForAFinishedTaskIsIgnored() {
        // 같은 결과가 큐에 두 번 들어온 경우. 판정은 그대로지만 메일 중복 방지 키가
        // 만료된 뒤라면 리포트가 한 번 더 나가므로 여기서 끊어야 한다.
        TaskStatus done = new TaskStatus("t8", AgentStep.PASSED, true, 0, null,
                LocalDateTime.of(2026, 8, 3, 11, 55), LocalDateTime.of(2026, 8, 3, 12, 0),
                "https://github.com/phdcoco/QuickByte_Demo", "main", "d1c5c5e",
                null, ChaosOptions.NONE, null);
        when(taskStatusRepository.findById("t8")).thenReturn(Optional.of(done));

        consumer.process(Map.of("request_id", "t8", "status", "success"));

        verify(taskStatusRepository, never()).save(any());
        verify(historyRepository, never()).upsert(any());
    }

    @Test
    void unknownMessageTypeIsIgnored() {
        consumer.process(Map.of("type", "heartbeat", "request_id", "t6"));

        verify(taskStatusRepository, never()).save(any());
        verify(historyRepository, never()).upsert(any());
    }

    @Test
    void unknownStepProgressIsIgnored() {
        when(taskStatusRepository.findById("t7")).thenReturn(Optional.of(queued("t7")));

        consumer.process(Map.of("type", "progress", "request_id", "t7", "step", "DEPLOYING"));

        verify(taskStatusRepository, never()).save(any());
    }
}
