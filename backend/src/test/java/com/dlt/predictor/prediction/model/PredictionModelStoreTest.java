package com.dlt.predictor.prediction.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PredictionModelStoreTest {

    @Test
    void rejectsLegacyFourModelActivationBeforeRepositoryChanges() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        PredictionModelStore store = new PredictionModelStore(repository);

        assertThatThrownBy(() -> store.activateBatch(List.of(
                snapshot(PredictionModelType.LOGISTIC_REGRESSION, "batch-a", 99L),
                snapshot(PredictionModelType.VECTOR_TRANSITION, "batch-a", 99L),
                snapshot(PredictionModelType.DYNAMIC_ENSEMBLE, "batch-a", 99L),
                snapshot(PredictionModelType.DECAYED_FREQUENCY, "batch-a", 99L))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("五种模型");

        verify(repository, never()).deactivateAllActive();
    }

    @Test
    void treatsLegacyFourModelActiveBatchAsIncomplete() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        when(repository.findByStatusOrderByModelTypeAsc(PredictionModelStatus.ACTIVE)).thenReturn(List.of(
                PredictionModelEntity.from(snapshot(PredictionModelType.LOGISTIC_REGRESSION, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.VECTOR_TRANSITION, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.DYNAMIC_ENSEMBLE, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.DECAYED_FREQUENCY, "batch-a", 99L))));
        PredictionModelStore store = new PredictionModelStore(repository);

        assertThat(store.activeBatch()).isEmpty();
    }

    @Test
    void returnsCompleteFiveModelBatchOnlyWhenBatchAndWaterlineMatch() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> entities = List.of(
                PredictionModelEntity.from(snapshot(PredictionModelType.LOGISTIC_REGRESSION, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.VECTOR_TRANSITION, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.DYNAMIC_ENSEMBLE, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.DECAYED_FREQUENCY, "batch-a", 99L)),
                PredictionModelEntity.from(snapshot(PredictionModelType.FREQUENCY_SIMILARITY, "batch-a", 99L)));
        when(repository.findByStatusOrderByModelTypeAsc(PredictionModelStatus.ACTIVE)).thenReturn(entities);
        PredictionModelStore store = new PredictionModelStore(repository);

        assertThat(store.activeBatch()).isPresent();
        assertThat(store.activeBatch().orElseThrow()).hasSize(5);
    }

    @Test
    void researchSourceCanUseInactiveOrMixedStatusWithinTheNewestCompleteBatch() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> newest = completeBatch("newest", PredictionModelStatus.INACTIVE);
        newest.getFirst().activate();
        List<PredictionModelEntity> ordered = new ArrayList<>(newest);
        ordered.addAll(completeBatch("older", PredictionModelStatus.ACTIVE));
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

        List<ModelSnapshot> source = latestSource(new PredictionModelStore(repository));

        assertThat(source).hasSize(5).allSatisfy(snapshot ->
                assertThat(snapshot.batchVersion()).isEqualTo("newest"));
        assertThat(source).extracting(ModelSnapshot::status)
                .contains(PredictionModelStatus.ACTIVE, PredictionModelStatus.INACTIVE);
        verify(repository).findAllByOrderByTrainedAtDescIdDesc();
        verifyNoMoreInteractions(repository);
    }

    @Test
    void researchSourceFallsBackPastANewerIncompleteBatchWithoutMixingBatches() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> ordered = new ArrayList<>(completeBatch("incomplete", PredictionModelStatus.INACTIVE)
                .subList(0, 4));
        ordered.addAll(completeBatch("complete", PredictionModelStatus.ACTIVE));
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

        List<ModelSnapshot> source = latestSource(new PredictionModelStore(repository));

        assertThat(source).hasSize(5).allSatisfy(snapshot ->
                assertThat(snapshot.batchVersion()).isEqualTo("complete"));
    }

    @Test
    void researchSourceDoesNotCombineSeparateIncompleteBatchesIntoACompleteSet() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> ordered = new ArrayList<>(completeBatch("first", PredictionModelStatus.INACTIVE)
                .subList(0, 4));
        ordered.add(completeBatch("second", PredictionModelStatus.INACTIVE).getLast());
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

        assertThat(new PredictionModelStore(repository).latestCompleteBatch()).isEmpty();
    }

    @Test
    void researchSourceRejectsDuplicateTypesEvenWhenAllFiveTypesArePresent() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> ordered = new ArrayList<>(completeBatch("duplicate", PredictionModelStatus.INACTIVE));
        ordered.add(PredictionModelEntity.from(snapshot(PredictionModelType.LOGISTIC_REGRESSION, "duplicate", 99L)));
        ordered.addAll(completeBatch("complete", PredictionModelStatus.INACTIVE));
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

        assertThat(latestSource(new PredictionModelStore(repository)))
                .allSatisfy(snapshot -> assertThat(snapshot.batchVersion()).isEqualTo("complete"));
    }

    @Test
    void researchSourceRejectsBatchesWhoseDrawIdIssueDateOrDrawCountDoNotAgree() {
        for (ModelSnapshot inconsistent : List.of(
                snapshot(PredictionModelType.LOGISTIC_REGRESSION, "inconsistent", 100L, "2026099", LocalDate.of(2026, 9, 1), 100),
                snapshot(PredictionModelType.LOGISTIC_REGRESSION, "inconsistent", 99L, "2026100", LocalDate.of(2026, 9, 1), 100),
                snapshot(PredictionModelType.LOGISTIC_REGRESSION, "inconsistent", 99L, "2026099", LocalDate.of(2026, 9, 2), 100),
                snapshot(PredictionModelType.LOGISTIC_REGRESSION, "inconsistent", 99L, "2026099", LocalDate.of(2026, 9, 1), 101))) {
            PredictionModelRepository repository = mock(PredictionModelRepository.class);
            List<PredictionModelEntity> ordered = new ArrayList<>(completeBatch("inconsistent", PredictionModelStatus.INACTIVE));
            ordered.set(0, PredictionModelEntity.from(inconsistent));
            ordered.addAll(completeBatch("complete", PredictionModelStatus.INACTIVE));
            when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

            assertThat(latestSource(new PredictionModelStore(repository)))
                    .allSatisfy(snapshot -> assertThat(snapshot.batchVersion()).isEqualTo("complete"));
        }
    }

    @Test
    void researchSourceKeepsRepositoryRecencyOrderWhenBatchRowsAreInterleaved() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        List<PredictionModelEntity> newer = completeBatch("newer", PredictionModelStatus.INACTIVE);
        List<PredictionModelEntity> older = completeBatch("older", PredictionModelStatus.ACTIVE);
        List<PredictionModelEntity> ordered = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            ordered.add(newer.get(index));
            ordered.add(older.get(index));
        }
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(ordered);

        assertThat(latestSource(new PredictionModelStore(repository)))
                .allSatisfy(snapshot -> assertThat(snapshot.batchVersion()).isEqualTo("newer"));
    }

    @Test
    void researchSourceIsAbsentWhenNoModelHistoryExists() {
        PredictionModelRepository repository = mock(PredictionModelRepository.class);
        when(repository.findAllByOrderByTrainedAtDescIdDesc()).thenReturn(List.of());

        assertThat(new PredictionModelStore(repository).latestCompleteBatch()).isEmpty();
    }

    private static List<PredictionModelEntity> completeBatch(String batch, PredictionModelStatus status) {
        return Arrays.stream(PredictionModelType.values())
                .map(type -> PredictionModelEntity.from(snapshot(type, batch, 99L).withStatus(status)))
                .toList();
    }

    private static List<ModelSnapshot> latestSource(PredictionModelStore store) {
        Optional<List<ModelSnapshot>> source = store.latestCompleteBatch();
        assertThat(source).isPresent();
        return source.orElseThrow();
    }

    private static ModelSnapshot snapshot(PredictionModelType type, String batch, long waterline) {
        return snapshot(type, batch, waterline, "2026099", LocalDate.of(2026, 9, 1), 100);
    }

    private static ModelSnapshot snapshot(PredictionModelType type, String batch, long waterline,
            String issue, LocalDate date, int drawCount) {
        return new ModelSnapshot(
                type,
                type.name().toLowerCase() + "-1",
                "algorithm-v1",
                batch,
                PredictionModelStatus.INACTIVE,
                "{}",
                20,
                drawCount,
                80,
                waterline,
                issue,
                date,
                Instant.parse("2026-09-23T08:00:00Z"),
                metrics());
    }

    private static ModelMetrics metrics() {
        return new ModelMetrics(
                0.4, 0.5, 0.8, 0.4,
                0.41, 0.51, 25.0 / 35, 4.0 / 12,
                true, true);
    }
}
