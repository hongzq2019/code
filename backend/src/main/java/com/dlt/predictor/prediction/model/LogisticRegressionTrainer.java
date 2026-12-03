package com.dlt.predictor.prediction.model;

import java.util.List;

public class LogisticRegressionTrainer {

    private static final int MAX_ITERATIONS = 40;
    private static final int MAX_BACKTRACKS = 20;
    private static final double GRADIENT_TOLERANCE = 1.0e-9;
    private static final double DIAGONAL_JITTER = 1.0e-12;
    private static final double ARMIJO = 1.0e-4;
    private static final double L2 = 0.001;
    private static final double EPSILON = 1.0e-12;

    public double[] train(List<BinarySample> samples, NumberZone zone) {
        if (samples == null || samples.isEmpty()) {
            throw new IllegalArgumentException("训练样本不能为空");
        }
        int featureCount = samples.getFirst().features().length;
        double[][] rows = new double[samples.size()][featureCount + 1];
        int[] labels = new int[samples.size()];
        for (int row = 0; row < samples.size(); row++) {
            BinarySample sample = samples.get(row);
            if (sample.features() == null || sample.features().length != featureCount
                    || (sample.label() != 0 && sample.label() != 1)) {
                throw new IllegalArgumentException("训练特征维度必须一致，标签必须为 0 或 1");
            }
            rows[row][0] = 1;
            labels[row] = sample.label();
            for (int feature = 0; feature < featureCount; feature++) {
                double value = sample.features()[feature];
                if (!Double.isFinite(value)) {
                    throw new IllegalArgumentException("训练特征必须是有限数值");
                }
                rows[row][feature + 1] = value;
            }
        }
        double[] weights = new double[featureCount + 1];
        double prevalence = Math.max(EPSILON, Math.min(1 - EPSILON,
                samples.stream().mapToInt(BinarySample::label).average().orElseThrow()));
        weights[0] = Math.log(prevalence / (1 - prevalence));
        // Same mean logistic loss + L2/2 * ||non-intercept weights||² as before.
        // Newton curvature accelerates repeated causal fits; every search has a fixed budget.
        for (int iteration = 0; iteration < MAX_ITERATIONS; iteration++) {
            double[] gradient = new double[weights.length];
            double[][] hessian = new double[weights.length][weights.length];
            for (int row = 0; row < rows.length; row++) {
                double probability = sigmoid(dot(weights, rows[row]));
                double error = (probability - labels[row]) / rows.length;
                double curvature = probability * (1 - probability) / rows.length;
                for (int first = 0; first < weights.length; first++) {
                    gradient[first] += error * rows[row][first];
                    for (int second = 0; second <= first; second++) {
                        hessian[first][second] += curvature * rows[row][first] * rows[row][second];
                    }
                }
            }
            for (int index = 1; index < weights.length; index++) {
                gradient[index] += L2 * weights[index];
                hessian[index][index] += L2;
            }
            double largestGradient = 0;
            for (int first = 0; first < weights.length; first++) {
                largestGradient = Math.max(largestGradient, Math.abs(gradient[first]));
                for (int second = 0; second < first; second++) {
                    hessian[second][first] = hessian[first][second];
                }
                // A numerical aid for the linear solve, not an intercept penalty in the objective.
                hessian[first][first] += DIAGONAL_JITTER;
            }
            if (largestGradient <= GRADIENT_TOLERANCE) {
                break;
            }
            double[] direction = solve(hessian, gradient);
            if (direction == null) {
                break;
            }
            double descent = dot(gradient, direction);
            if (!Double.isFinite(descent) || descent <= 0) {
                break;
            }
            double currentLoss = objective(rows, labels, weights);
            double step = 1;
            boolean accepted = false;
            for (int backtrack = 0; backtrack < MAX_BACKTRACKS; backtrack++) {
                double[] trial = new double[weights.length];
                for (int index = 0; index < weights.length; index++) {
                    trial[index] = weights[index] - step * direction[index];
                }
                double trialLoss = objective(rows, labels, trial);
                if (Double.isFinite(trialLoss) && trialLoss <= currentLoss - ARMIJO * step * descent) {
                    weights = trial;
                    accepted = true;
                    break;
                }
                step *= 0.5;
            }
            if (!accepted) {
                break;
            }
        }
        return weights;
    }

    private static double objective(double[][] rows, int[] labels, double[] weights) {
        double loss = 0;
        for (int row = 0; row < rows.length; row++) {
            double value = dot(weights, rows[row]);
            double signed = labels[row] == 0 ? value : -value;
            loss += (Math.max(signed, 0) + Math.log1p(Math.exp(-Math.abs(signed)))) / rows.length;
        }
        for (int index = 1; index < weights.length; index++) {
            loss += 0.5 * L2 * weights[index] * weights[index];
        }
        return loss;
    }

    private static double sigmoid(double value) {
        if (value >= 0) {
            return 1.0 / (1.0 + Math.exp(-value));
        }
        double exponential = Math.exp(value);
        return exponential / (1 + exponential);
    }

    private static double dot(double[] left, double[] right) {
        double value = 0;
        for (int index = 0; index < left.length; index++) {
            value += left[index] * right[index];
        }
        return value;
    }

    /** Partial pivoting; a non-finite system leaves the last finite, accepted iterate intact. */
    private static double[] solve(double[][] matrix, double[] gradient) {
        int size = gradient.length;
        double[] solution = gradient.clone();
        for (int column = 0; column < size; column++) {
            int pivot = column;
            for (int row = column + 1; row < size; row++) {
                if (Math.abs(matrix[row][column]) > Math.abs(matrix[pivot][column])) {
                    pivot = row;
                }
            }
            if (!Double.isFinite(matrix[pivot][column]) || Math.abs(matrix[pivot][column]) < 1.0e-18) {
                return null;
            }
            double[] swappedRow = matrix[column];
            matrix[column] = matrix[pivot];
            matrix[pivot] = swappedRow;
            double swappedValue = solution[column];
            solution[column] = solution[pivot];
            solution[pivot] = swappedValue;
            for (int row = column + 1; row < size; row++) {
                double factor = matrix[row][column] / matrix[column][column];
                for (int entry = column + 1; entry < size; entry++) {
                    matrix[row][entry] -= factor * matrix[column][entry];
                }
                solution[row] -= factor * solution[column];
            }
        }
        for (int row = size - 1; row >= 0; row--) {
            for (int column = row + 1; column < size; column++) {
                solution[row] -= matrix[row][column] * solution[column];
            }
            solution[row] /= matrix[row][row];
            if (!Double.isFinite(solution[row])) {
                return null;
            }
        }
        return solution;
    }

    public double predict(double[] weights, double[] features) {
        double value = weights[0];
        for (int index = 0; index < features.length; index++) {
            value += weights[index + 1] * features[index];
        }
        value = Math.max(-35, Math.min(35, value));
        double probability = 1.0 / (1.0 + Math.exp(-value));
        return Math.max(EPSILON, Math.min(1.0 - EPSILON, probability));
    }
}
