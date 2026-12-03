package com.dlt.predictor.prediction.model;

import com.dlt.predictor.lottery.DltNumbers;
import com.dlt.predictor.lottery.Draw;
import com.dlt.predictor.lottery.DrawStore;
import com.dlt.predictor.prediction.dto.EnsembleWeightsResponse;
import com.dlt.predictor.prediction.dto.ModelMetricsResponse;
import com.dlt.predictor.prediction.dto.ModelPredictionResponse;
import com.dlt.predictor.prediction.dto.PredictionResponse;
import com.dlt.predictor.prediction.dto.ResearchPredictionResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.EnumMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;

/**
 *
 * 使用同一生效批次的五种模型预测下一期开奖。
 *
 */
@Service
public class NextDrawPredictionService {

    private static final String DISCLAIMER = "仅基于历史开奖数据进行统计建模，用于分析与娱乐，不构成中奖承诺。";

    private final DrawStore drawStore;
    private final PredictionModelStore modelStore;
    private final VectorTransitionPredictor vectorPredictor;
    private final ObjectMapper objectMapper;

    public NextDrawPredictionService(
            DrawStore drawStore,
            PredictionModelStore modelStore,
            VectorTransitionPredictor vectorPredictor,
            ObjectMapper objectMapper) {
        this.drawStore = drawStore;
        this.modelStore = modelStore;
        this.vectorPredictor = vectorPredictor;
        this.objectMapper = objectMapper;
    }

    public PredictionResponse predict() {
        List<ModelSnapshot> batch = modelStore.activeBatch()
                .orElseThrow(() -> new ModelUnavailableException(
                        "当前没有完整生效的五模型批次；请在管理页查看训练和独立验收结果，未通过验收的 INACTIVE 候选不会用于预测"));
        return predictBatch(batch, drawStore.allChronological());
    }

    /** Read-only, bounded refit using a source batch's frozen hyperparameters, never a new search. */
    public ResearchPredictionResponse reference() {
        List<Draw> history = List.copyOf(drawStore.allChronological());
        if (history.size() <= TrainingDatasetBuilder.FEATURE_WINDOW) {
            throw new ModelUnavailableException("至少需要 21 期历史开奖生成研究参考号码");
        }
        List<ModelSnapshot> source = modelStore.latestCompleteBatch()
                .orElseThrow(() -> new ModelUnavailableException("尚无完整的五模型来源批次，请先训练后生成研究参考号码"));
        int fittedCount = source.getFirst().drawCount();
        if (fittedCount < TrainingDatasetBuilder.FEATURE_WINDOW || fittedCount > history.size()) {
            throw new ModelUnavailableException("研究来源批次的历史水位不匹配，请重新训练");
        }
        ModelSnapshot sourceLogistic = source.stream()
                .filter(model -> model.type() == PredictionModelType.LOGISTIC_REGRESSION).findFirst()
                .orElseThrow(() -> new ModelUnavailableException("研究来源批次不完整，请重新训练"));
        LogisticModelArtifact sourceArtifact = decode(sourceLogistic.configJson(), LogisticModelArtifact.class, "逻辑回归");
        if (sourceArtifact.artifactVersion() != 3 || sourceArtifact.trainingHistoryFingerprint() == null
                || sourceArtifact.trainingHistoryFingerprint().isBlank()) {
            throw new ModelUnavailableException("研究来源模型缺少可验证的历史指纹，请重新训练");
        }
        // Validate the original artifacts and their dependency versions BEFORE replacing any parameters.
        predictBatch(source, history.subList(0, fittedCount));
        String fingerprint = TrainingHistoryFingerprint.calculate(history);
        PredictionResponse prediction = predictBatch(refitReference(source, history), history);
        if (!fingerprint.equals(TrainingHistoryFingerprint.calculate(drawStore.allChronological()))) {
            throw new ModelUnavailableException("计算期间历史开奖发生变化，请重试生成研究参考号码");
        }
        return new ResearchPredictionResponse("RESEARCH_REFERENCE", source.getFirst().batchVersion(),
                "研究参考，未通过正式独立验收；不代表优于随机选号。展示的回测指标来自来源批次，仅供诊断，不是本次全历史重拟合的独立验证结果。", prediction);
    }

    private List<ModelSnapshot> refitReference(List<ModelSnapshot> source, List<Draw> history) {
        Map<PredictionModelType, ModelSnapshot> models = new EnumMap<>(PredictionModelType.class);
        source.forEach(model -> models.put(model.type(), model));
        LogisticModelArtifact logistic = decode(models.get(PredictionModelType.LOGISTIC_REGRESSION).configJson(),
                LogisticModelArtifact.class, "逻辑回归");
        VectorTransitionArtifact vector = decode(models.get(PredictionModelType.VECTOR_TRANSITION).configJson(),
                VectorTransitionArtifact.class, "向量转移");
        EnsembleArtifact ensemble = decode(models.get(PredictionModelType.DYNAMIC_ENSEMBLE).configJson(),
                EnsembleArtifact.class, "动态集成");
        FrequencySimilarityArtifact hybrid = decode(models.get(PredictionModelType.FREQUENCY_SIMILARITY).configJson(),
                FrequencySimilarityArtifact.class, "高频相似融合");
        String batchVersion = "reference-" + UUID.randomUUID();
        Map<PredictionModelType, String> versions = new EnumMap<>(PredictionModelType.class);
        for (PredictionModelType type : PredictionModelType.values()) {
            versions.put(type, batchVersion + "-" + type.name());
        }
        DecayedFrequencyCalculator normal = new DecayedFrequencyCalculator();
        GaussianZonePrediction front = normal.fit(history, NumberZone.FRONT);
        GaussianZonePrediction back = normal.fit(history, NumberZone.BACK);
        Map<PredictionModelType, Object> artifacts = new EnumMap<>(PredictionModelType.class);
        artifacts.put(PredictionModelType.LOGISTIC_REGRESSION,
                new NextDrawModelTrainer().fitLatest(history, logistic.trainingWindow()));
        artifacts.put(PredictionModelType.VECTOR_TRANSITION, new VectorTransitionArtifact(3,
                vector.frontParameters(), vector.backParameters(), vector.vectorVersion(), history.getLast().id()));
        artifacts.put(PredictionModelType.DYNAMIC_ENSEMBLE, new EnsembleArtifact(1,
                ensemble.frontLogisticWeight(), ensemble.backLogisticWeight(),
                versions.get(PredictionModelType.LOGISTIC_REGRESSION), versions.get(PredictionModelType.VECTOR_TRANSITION)));
        artifacts.put(PredictionModelType.DECAYED_FREQUENCY, new DecayedFrequencyArtifact(2, history.size(),
                front.distributions(), back.distributions(), front.scores().values(), back.scores().values()));
        artifacts.put(PredictionModelType.FREQUENCY_SIMILARITY, new FrequencySimilarityArtifact(1,
                hybrid.frontDecayedFrequencyWeight(), hybrid.backDecayedFrequencyWeight(),
                versions.get(PredictionModelType.DECAYED_FREQUENCY), versions.get(PredictionModelType.VECTOR_TRANSITION)));
        Draw latest = history.getLast();
        Instant trainedAt = Instant.now();
        List<ModelSnapshot> snapshots = new ArrayList<>();
        for (ModelSnapshot original : source) {
            try {
                snapshots.add(new ModelSnapshot(original.type(), versions.get(original.type()), original.algorithmVersion(),
                        batchVersion, PredictionModelStatus.INACTIVE, objectMapper.writeValueAsString(artifacts.get(original.type())),
                        original.featureWindow(), history.size(), original.type() == PredictionModelType.LOGISTIC_REGRESSION
                        ? (logistic.trainingWindow() == 0 ? history.size() - 20 : logistic.trainingWindow() - 20) * 47
                        : original.sampleCount(), latest.id(), latest.issueNo(), latest.drawDate(), trainedAt, original.metrics()));
            } catch (JsonProcessingException exception) {
                throw new ModelUnavailableException("无法构建研究参考模型参数");
            }
        }
        return List.copyOf(snapshots);
    }

    private PredictionResponse predictBatch(List<ModelSnapshot> batch, List<Draw> history) {
        Map<PredictionModelType, ModelSnapshot> models = new EnumMap<>(PredictionModelType.class);
        batch.forEach(snapshot -> models.put(snapshot.type(), snapshot));
        if (batch.size() != PredictionModelType.values().length || models.size() != batch.size()
                || batch.stream().map(ModelSnapshot::batchVersion).distinct().count() != 1) {
            throw new ModelUnavailableException("模型批次不完整或包含不一致的版本");
        }

        if (history.size() < TrainingDatasetBuilder.FEATURE_WINDOW) {
            throw new ModelUnavailableException("开奖记录不足，无法预测下一期");
        }
        Draw latest = history.getLast();
        if (batch.stream().anyMatch(snapshot -> snapshot.trainedThroughDrawId() != latest.id()
                || snapshot.drawCount() != history.size()
                || !latest.issueNo().equals(snapshot.trainedThroughIssueNo())
                || !latest.drawDate().equals(snapshot.trainedThroughDate()))) {
            throw new ModelUnavailableException("模型尚未覆盖最新开奖，请先在管理页重训模型");
        }
        ModelSnapshot logisticSnapshot = models.get(PredictionModelType.LOGISTIC_REGRESSION);
        ModelSnapshot vectorSnapshot = models.get(PredictionModelType.VECTOR_TRANSITION);
        ModelSnapshot ensembleSnapshot = models.get(PredictionModelType.DYNAMIC_ENSEMBLE);
        ModelSnapshot decayedSnapshot = models.get(PredictionModelType.DECAYED_FREQUENCY);
        ModelSnapshot frequencySimilaritySnapshot = models.get(PredictionModelType.FREQUENCY_SIMILARITY);
        LogisticModelArtifact logisticArtifact = decode(
                logisticSnapshot.configJson(), LogisticModelArtifact.class, "逻辑回归");
        VectorTransitionArtifact vectorArtifact = decode(
                vectorSnapshot.configJson(), VectorTransitionArtifact.class, "向量转移");
        EnsembleArtifact ensembleArtifact = decode(
                ensembleSnapshot.configJson(), EnsembleArtifact.class, "动态集成");
        DecayedFrequencyArtifact decayedArtifact = decode(
                decayedSnapshot.configJson(), DecayedFrequencyArtifact.class, "历史正态分布");
        FrequencySimilarityArtifact frequencySimilarityArtifact = decode(
                frequencySimilaritySnapshot.configJson(), FrequencySimilarityArtifact.class, "高频相似融合");
        validateArtifacts(logisticArtifact, vectorArtifact, ensembleArtifact, logisticSnapshot, vectorSnapshot);
        if (logisticArtifact.artifactVersion() == 3 && !TrainingHistoryFingerprint.calculate(history)
                .equals(logisticArtifact.trainingHistoryFingerprint())) {
            throw new ModelUnavailableException("历史开奖已发生变化，请先重新训练模型");
        }
        validateDecayedFrequency(decayedArtifact, decayedSnapshot.drawCount());
        validateFrequencySimilarity(
                frequencySimilarityArtifact, decayedSnapshot, vectorSnapshot);

        NextDrawModelTrainer logisticTrainer = new NextDrawModelTrainer();
        CandidateScores logisticFront = logisticTrainer.scoreLatest(
                history, NumberZone.FRONT, logisticArtifact.frontWeights());
        CandidateScores logisticBack = logisticTrainer.scoreLatest(
                history, NumberZone.BACK, logisticArtifact.backWeights());
        CandidateScores vectorFront = vectorPredictor.predictLatest(
                history, NumberZone.FRONT, vectorArtifact.frontParameters());
        CandidateScores vectorBack = vectorPredictor.predictLatest(
                history, NumberZone.BACK, vectorArtifact.backParameters());
        DynamicEnsembleTrainer ensembleTrainer = new DynamicEnsembleTrainer();
        CandidateScores ensembleFront = ensembleTrainer.combine(
                logisticFront, vectorFront, ensembleArtifact.frontLogisticWeight());
        CandidateScores ensembleBack = ensembleTrainer.combine(
                logisticBack, vectorBack, ensembleArtifact.backLogisticWeight());
        DecayedFrequencyCalculator gaussianCalculator = new DecayedFrequencyCalculator();
        CandidateScores decayedFront = gaussianCalculator.predict(decayedArtifact.frontDistributions(), NumberZone.FRONT);
        CandidateScores decayedBack = gaussianCalculator.predict(decayedArtifact.backDistributions(), NumberZone.BACK);
        FrequencySimilarityTrainer frequencySimilarityTrainer = new FrequencySimilarityTrainer();
        CandidateScores frequencySimilarityFront = frequencySimilarityTrainer.combine(
                decayedFront, vectorFront, frequencySimilarityArtifact.frontDecayedFrequencyWeight());
        CandidateScores frequencySimilarityBack = frequencySimilarityTrainer.combine(
                decayedBack, vectorBack, frequencySimilarityArtifact.backDecayedFrequencyWeight());

        EnsembleWeightsResponse weights = new EnsembleWeightsResponse(
                ensembleArtifact.frontLogisticWeight(), ensembleArtifact.frontVectorWeight(),
                ensembleArtifact.backLogisticWeight(), ensembleArtifact.backVectorWeight(),
                ensembleArtifact.logisticModelVersion(), ensembleArtifact.vectorModelVersion());
        return new PredictionResponse(
                Instant.now(),
                latest.issueNo(),
                DISCLAIMER,
                List.of(
                        response(logisticSnapshot, "逻辑回归", logisticFront, logisticBack, null),
                        response(vectorSnapshot, "向量转移", vectorFront, vectorBack, null),
                        response(ensembleSnapshot, "动态集成", ensembleFront, ensembleBack, weights),
                        response(decayedSnapshot, "历史正态分布", decayedFront, decayedBack, null),
                        response(frequencySimilaritySnapshot, "高频相似融合",
                                frequencySimilarityFront, frequencySimilarityBack, null)));
    }

    private static ModelPredictionResponse response(
            ModelSnapshot snapshot,
            String name,
            CandidateScores front,
            CandidateScores back,
            EnsembleWeightsResponse weights) {
        DltNumbers numbers = DltNumbers.of(
                PredictionMetricsCalculator.topNumbers(front, NumberZone.FRONT.selectionCount()),
                PredictionMetricsCalculator.topNumbers(back, NumberZone.BACK.selectionCount()));
        return new ModelPredictionResponse(
                snapshot.type(), name, numbers, front.values(), back.values(), snapshot.modelVersion(),
                snapshot.trainedAt(), snapshot.drawCount(), snapshot.trainedThroughIssueNo(),
                ModelMetricsResponse.from(snapshot.metrics()), weights,
                snapshot.metrics().frontMeanHits() > snapshot.metrics().frontBaselineHits(),
                snapshot.metrics().backMeanHits() > snapshot.metrics().backBaselineHits());
    }

    private static void validateArtifacts(
            LogisticModelArtifact logistic,
            VectorTransitionArtifact vector,
            EnsembleArtifact ensemble,
            ModelSnapshot logisticSnapshot,
            ModelSnapshot vectorSnapshot) {
        if ((logistic.artifactVersion() != 2 && logistic.artifactVersion() != 3)
                || vector.artifactVersion() != 3 || ensemble.artifactVersion() != 1) {
            throw new ModelUnavailableException("模型参数版本不受支持，请重新训练");
        }
        if (logistic.featureWindow() != TrainingDatasetBuilder.FEATURE_WINDOW
                || !isValidWeights(logistic.frontWeights()) || !isValidWeights(logistic.backWeights())
                || (logistic.trainingWindow() != 0 && (logistic.trainingWindow() < 21
                || logistic.trainingWindow() > logisticSnapshot.drawCount()))) {
            throw new ModelUnavailableException("逻辑回归模型参数已损坏，请重新训练");
        }
        if (!isValidVectorParameters(vector.frontParameters())
                || !isValidVectorParameters(vector.backParameters())
                || vector.frontParameters().historyWindow() > vectorSnapshot.drawCount()
                || vector.backParameters().historyWindow() > vectorSnapshot.drawCount()
                || !VectorTransitionModelTrainer.VECTOR_VERSION.equals(vector.vectorVersion())
                || vector.indexedThroughDrawId() != vectorSnapshot.trainedThroughDrawId()) {
            throw new ModelUnavailableException("向量转移模型参数已损坏，请重新训练");
        }
        if (!isValidWeight(ensemble.frontLogisticWeight()) || !isValidWeight(ensemble.backLogisticWeight())) {
            throw new ModelUnavailableException("动态集成模型参数已损坏，请重新训练");
        }
        if (!logisticSnapshot.modelVersion().equals(ensemble.logisticModelVersion())
                || !vectorSnapshot.modelVersion().equals(ensemble.vectorModelVersion())) {
            throw new ModelUnavailableException("动态集成模型引用的基础模型版本不一致");
        }
    }

    private static void validateDecayedFrequency(DecayedFrequencyArtifact artifact, int drawCount) {
        if (artifact.artifactVersion() != 2 || artifact.historyDrawCount() != drawCount
                || !isCompleteProbabilityMap(artifact.frontProbabilities(), NumberZone.FRONT.candidateCount())
                || !isCompleteProbabilityMap(artifact.backProbabilities(), NumberZone.BACK.candidateCount())) {
            throw new ModelUnavailableException("历史正态分布模型参数已损坏或版本过旧，请重新训练");
        }
        try {
            DecayedFrequencyCalculator calculator = new DecayedFrequencyCalculator();
            Map<Integer, Double> front = calculator.predict(artifact.frontDistributions(), NumberZone.FRONT).values();
            Map<Integer, Double> back = calculator.predict(artifact.backDistributions(), NumberZone.BACK).values();
            if (front.entrySet().stream().anyMatch(entry ->
                    Math.abs(entry.getValue() - artifact.frontProbabilities().get(entry.getKey())) > 1.0e-9)
                    || back.entrySet().stream().anyMatch(entry ->
                    Math.abs(entry.getValue() - artifact.backProbabilities().get(entry.getKey())) > 1.0e-9)) {
                throw new IllegalArgumentException("候选概率与正态分布参数不一致");
            }
        } catch (IllegalArgumentException exception) {
            throw new ModelUnavailableException("历史正态分布模型参数已损坏，请重新训练");
        }
    }

    private static void validateFrequencySimilarity(
            FrequencySimilarityArtifact artifact,
            ModelSnapshot decayedSnapshot,
            ModelSnapshot vectorSnapshot) {
        if (artifact.artifactVersion() != 1
                || !isValidWeight(artifact.frontDecayedFrequencyWeight())
                || !isValidWeight(artifact.backDecayedFrequencyWeight())) {
            throw new ModelUnavailableException("高频相似融合模型参数已损坏，请重新训练");
        }
        if (!decayedSnapshot.modelVersion().equals(artifact.decayedFrequencyModelVersion())
                || !vectorSnapshot.modelVersion().equals(artifact.vectorModelVersion())) {
            throw new ModelUnavailableException("高频相似融合模型引用的基础模型版本不一致");
        }
    }

    private static boolean isCompleteProbabilityMap(Map<Integer, Double> values, int count) {
        return values != null
                && values.size() == count
                && IntStream.rangeClosed(1, count).allMatch(values::containsKey)
                && values.values().stream().allMatch(value -> value != null
                        && Double.isFinite(value)
                        && value >= 0.0
                        && value <= 1.0);
    }

    private static boolean isValidVectorParameters(VectorTransitionParameters parameters) {
        return parameters != null && parameters.isValid() && parameters.priorStrength() > 0;
    }

    private static boolean isValidWeight(double value) {
        return Double.isFinite(value) && value >= 0.0 && value <= 1.0;
    }

    private static boolean isValidWeights(double[] values) {
        return values != null && values.length == 7 && Arrays.stream(values).allMatch(Double::isFinite);
    }

    private <T> T decode(String json, Class<T> type, String modelName) {
        try {
            T artifact = objectMapper.readValue(json, type);
            if (artifact == null) {
                throw new ModelUnavailableException(modelName + "模型参数为空，请重新训练");
            }
            return artifact;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw new ModelUnavailableException(modelName + "模型参数无法读取，请重新训练");
        }
    }
}
