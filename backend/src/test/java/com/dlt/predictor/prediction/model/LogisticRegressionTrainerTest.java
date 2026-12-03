package com.dlt.predictor.prediction.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class LogisticRegressionTrainerTest {

    @ParameterizedTest
    @EnumSource(NumberZone.class)
    void uninformativeFeaturesRecoverActualInclusionProbability(NumberZone zone) {
        List<BinarySample> samples = IntStream.rangeClosed(1, zone.candidateCount())
                .mapToObj(number -> new BinarySample(number, new double[6],
                        number <= zone.selectionCount() ? 1 : 0)).toList();
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();

        double probability = trainer.predict(trainer.train(samples, zone), new double[6]);

        assertThat(probability).isCloseTo(zone.selectionCount() / (double) zone.candidateCount(),
                org.assertj.core.data.Offset.offset(1.0e-6));
    }

    @Test
    void trainingIsDeterministicAndProducesProbabilities() {
        List<BinarySample> samples = List.of(
                new BinarySample(1, new double[]{1, 1, 1, 1, 0, 0}, 1),
                new BinarySample(2, new double[]{0, 0, 0, 0, 1, 0}, 0),
                new BinarySample(3, new double[]{1, 0.8, 0.7, 0.6, 0, 0.2}, 1),
                new BinarySample(4, new double[]{0, 0.1, 0.1, 0.1, 1, -0.1}, 0));
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();

        double[] first = trainer.train(samples, NumberZone.FRONT);
        double[] second = trainer.train(samples, NumberZone.FRONT);

        assertThat(first).containsExactly(second);
        assertThat(first).hasSize(7);
        assertThat(trainer.predict(first, samples.getFirst().features())).isBetween(0.0, 1.0);
    }

    @Test
    void convergesOnTheRegularizedObjectiveWithWeakFeatures() {
        // Small features expose fixed-step early stopping: a useful coefficient is about 4.88.
        List<BinarySample> samples = List.of(
                new BinarySample(1, new double[]{0.01, 0, 0, 0, 0, 0}, 1),
                new BinarySample(2, new double[]{-0.01, 0, 0, 0, 0, 0}, 0));

        double[] weights = new LogisticRegressionTrainer().train(samples, NumberZone.FRONT);

        assertThat(maximumObjectiveGradient(samples, weights)).isLessThan(1.0e-8);
        assertThat(objective(samples, weights)).isLessThan(0.69);
        assertThat(weights[0]).isCloseTo(0, org.assertj.core.data.Offset.offset(1.0e-8));
    }

    @Test
    void collinearFeaturesConvergeWithoutProducingNonFiniteCoefficients() {
        List<BinarySample> samples = new ArrayList<>();
        for (int index = 0; index < 40; index++) {
            double value = (index - 20) / 20.0;
            samples.add(new BinarySample(index + 1, new double[]{value, value, 0, 0.5, 0.5, 0},
                    index % 5 == 0 || index > 27 ? 1 : 0));
        }
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();

        double[] weights = trainer.train(samples, NumberZone.FRONT);

        assertThat(java.util.Arrays.stream(weights).allMatch(Double::isFinite)).isTrue();
        assertThat(maximumObjectiveGradient(samples, weights)).isLessThan(1.0e-8);
        assertThat(trainer.train(samples, NumberZone.FRONT)).containsExactly(weights);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void singleClassLabelsKeepFiniteWeightsAndProbabilities(int label) {
        List<BinarySample> samples = IntStream.range(0, 12)
                .mapToObj(index -> new BinarySample(index + 1,
                        new double[]{index / 12.0, 1, 1, 0, 0, 0}, label)).toList();
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();

        double[] weights = trainer.train(samples, NumberZone.BACK);
        double probability = trainer.predict(weights, samples.getFirst().features());

        assertThat(java.util.Arrays.stream(weights).allMatch(Double::isFinite)).isTrue();
        assertThat(probability).isBetween(1.0e-12, 1.0 - 1.0e-12);
        assertThat(probability).isCloseTo(label, org.assertj.core.data.Offset.offset(1.0e-8));
    }

    @Test
    void rejectsNonFiniteTrainingFeatures() {
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            assertThatThrownBy(() -> trainer.train(List.of(
                    new BinarySample(1, new double[]{invalid, 0, 0, 0, 0, 0}, 1)), NumberZone.FRONT))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsInconsistentFeatureDimensionsAndNonBinaryLabels() {
        LogisticRegressionTrainer trainer = new LogisticRegressionTrainer();
        assertThatThrownBy(() -> trainer.train(List.of(
                new BinarySample(1, new double[6], 1),
                new BinarySample(2, new double[5], 0)), NumberZone.FRONT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> trainer.train(List.of(
                new BinarySample(1, new double[6], 2)), NumberZone.FRONT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static double maximumObjectiveGradient(List<BinarySample> samples, double[] weights) {
        double[] gradient = new double[weights.length];
        for (BinarySample sample : samples) {
            double linear = weights[0];
            for (int feature = 0; feature < sample.features().length; feature++) {
                linear += weights[feature + 1] * sample.features()[feature];
            }
            double error = 1.0 / (1.0 + Math.exp(-linear)) - sample.label();
            gradient[0] += error / samples.size();
            for (int feature = 0; feature < sample.features().length; feature++) {
                gradient[feature + 1] += error * sample.features()[feature] / samples.size();
            }
        }
        double maximum = Math.abs(gradient[0]);
        for (int index = 1; index < weights.length; index++) {
            maximum = Math.max(maximum, Math.abs(gradient[index] + 0.001 * weights[index]));
        }
        return maximum;
    }

    private static double objective(List<BinarySample> samples, double[] weights) {
        double loss = 0;
        for (BinarySample sample : samples) {
            double linear = weights[0];
            for (int feature = 0; feature < sample.features().length; feature++) {
                linear += weights[feature + 1] * sample.features()[feature];
            }
            loss += (Math.max(linear, 0) - sample.label() * linear + Math.log1p(Math.exp(-Math.abs(linear))))
                    / samples.size();
        }
        for (int index = 1; index < weights.length; index++) {
            loss += 0.0005 * weights[index] * weights[index];
        }
        return loss;
    }
}
