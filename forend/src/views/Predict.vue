<script setup lang="ts">
/** 预测页：一次加载五种模型结果，通过下拉框只展示用户选中的一组号码。 */
import { computed, ref } from 'vue'
import NumberBalls from '../components/NumberBalls.vue'
import PageState from '../components/PageState.vue'
import RiskDisclaimer from '../components/RiskDisclaimer.vue'
import { createPrediction, createReferencePrediction } from '../api/prediction'
import { toUserMessage } from '../api/client'
import type {
  ModelPrediction,
  PredictionModelType,
  PredictionResult,
  ResearchPredictionResult,
} from '../types/prediction'

type PredictionMode = 'ACCEPTED_MODEL' | ResearchPredictionResult['mode']

const selectedModel = ref<PredictionModelType>('DYNAMIC_ENSEMBLE')
const result = ref<PredictionResult>()
const resultMode = ref<PredictionMode>()
const requestMode = ref<PredictionMode>()
const sourceBatchVersion = ref('')
const sourceWarning = ref('')
const loading = ref(false)
const errorMessage = ref('')

const modelOptions: Array<{ value: PredictionModelType; label: string }> = [
  { value: 'DYNAMIC_ENSEMBLE', label: '动态集成' },
  { value: 'LOGISTIC_REGRESSION', label: '逻辑回归' },
  { value: 'VECTOR_TRANSITION', label: '向量转移' },
  { value: 'DECAYED_FREQUENCY', label: '历史正态分布' },
  { value: 'FREQUENCY_SIMILARITY', label: '高频相似融合' },
]

const selectedPrediction = computed<ModelPrediction | undefined>(() =>
  result.value?.predictions.find((prediction) => prediction.type === selectedModel.value),
)
const isResearch = computed(() => resultMode.value === 'RESEARCH_REFERENCE')
const researchWarning = computed(() => isResearch.value
  ? `研究参考号码未通过独立验收，尚未证实优于随机。${sourceWarning.value}`
  : '',
)
const metricsTitle = computed(() => isResearch.value
  ? '来源批次历史回测（诊断参考）'
  : '模型历史回测',
)
const showBaselineBadge = computed(() => resultMode.value === 'ACCEPTED_MODEL'
  && selectedPrediction.value?.frontBeatsBaseline === true
  && selectedPrediction.value?.backBeatsBaseline === true,
)

function percentage(value: number): string {
  return `${(value * 100).toFixed(0)}%`
}

function clearResult(): void {
  result.value = undefined
  resultMode.value = undefined
  sourceBatchVersion.value = ''
  sourceWarning.value = ''
}

/** 两种入口分别请求完整批次；模型切换只读取本地结果。 */
async function submit(mode: PredictionMode = 'ACCEPTED_MODEL'): Promise<void> {
  if (loading.value) return
  loading.value = true
  requestMode.value = mode
  errorMessage.value = ''
  clearResult()
  try {
    if (mode === 'RESEARCH_REFERENCE') {
      const reference = await createReferencePrediction()
      result.value = reference.prediction
      sourceBatchVersion.value = reference.sourceBatchVersion
      sourceWarning.value = reference.warning
    } else {
      result.value = await createPrediction()
    }
    if (!selectedPrediction.value && result.value.predictions.length > 0) {
      selectedModel.value = result.value.predictions[0].type
    }
    resultMode.value = mode
  } catch (error) {
    clearResult()
    errorMessage.value = toUserMessage(error)
  } finally {
    loading.value = false
    requestMode.value = undefined
  }
}
</script>

<template>
  <el-card class="prediction-action-card">
    <template #header>下一期开奖参考</template>
    <div class="prediction-actions">
      <el-button
        type="primary"
        :loading="loading && requestMode === 'RESEARCH_REFERENCE'"
        :disabled="loading"
        @click="submit('RESEARCH_REFERENCE')"
      >
        生成研究参考号码
      </el-button>
      <el-button
        :loading="loading && requestMode === 'ACCEPTED_MODEL'"
        :disabled="loading"
        @click="submit('ACCEPTED_MODEL')"
      >
        已验收模型预测
      </el-button>
      <el-select v-model="selectedModel" aria-label="预测模型" class="prediction-model-select">
        <el-option
          v-for="option in modelOptions"
          :key="option.value"
          :label="option.label"
          :value="option.value"
        />
      </el-select>
    </div>
    <p>研究参考使用来源批次的固定参数与当前历史生成，未通过独立验收，尚未证实优于随机；已验收模型预测沿用原有验收条件。</p>
  </el-card>

  <PageState :loading="loading" :error="errorMessage" :empty="!selectedPrediction">
    <div v-if="result && selectedPrediction" class="prediction-result">
      <el-alert
        v-if="isResearch"
        type="warning"
        :closable="false"
        show-icon
        :title="researchWarning"
        description="以下历史回测指标属于来源批次，仅供诊断，不表示本次参考号码通过验收。"
      />
      <div class="prediction-grid">
        <el-card class="prediction-card">
          <template #header>
            <div class="prediction-card__header">
              <span>{{ selectedPrediction.name }}</span>
              <el-tag v-if="isResearch" type="warning">研究参考（未验收）</el-tag>
              <el-tag v-if="showBaselineBadge" type="success">回测平均命中高于随机</el-tag>
            </div>
          </template>

          <NumberBalls
            :front="selectedPrediction.numbers.front"
            :back="selectedPrediction.numbers.back"
          />

          <el-descriptions :column="2" border class="prediction-metadata">
            <el-descriptions-item label="结果类型">{{ isResearch ? '研究参考（未验收）' : '已验收模型预测' }}</el-descriptions-item>
            <el-descriptions-item label="生成时间">{{ result.generatedAt }}</el-descriptions-item>
            <el-descriptions-item v-if="isResearch" label="参数来源批次" :span="2">{{ sourceBatchVersion }}</el-descriptions-item>
            <el-descriptions-item :label="isResearch ? '临时模型版本' : '模型版本'" :span="2">{{ selectedPrediction.modelVersion }}</el-descriptions-item>
            <el-descriptions-item :label="isResearch ? '本次重拟合时间' : '训练时间'" :span="2">{{ selectedPrediction.trainedAt }}</el-descriptions-item>
            <el-descriptions-item label="预测依据">截至第 {{ result.basedOnIssueNo }} 期</el-descriptions-item>
            <el-descriptions-item :label="isResearch ? '本次重拟合历史数据' : '历史数据'" :span="2">
              数据截至第 {{ selectedPrediction.trainedThroughIssueNo }} 期（共 {{ selectedPrediction.drawCount }} 期历史）
            </el-descriptions-item>
          </el-descriptions>

          <el-descriptions :title="metricsTitle" :column="2" border class="prediction-metadata">
            <el-descriptions-item label="前区 LogLoss">
              {{ selectedPrediction.metrics.frontLogLoss.toFixed(4) }} / 随机基线 {{ selectedPrediction.metrics.frontBaselineLogLoss.toFixed(4) }}
            </el-descriptions-item>
            <el-descriptions-item label="后区 LogLoss">
              {{ selectedPrediction.metrics.backLogLoss.toFixed(4) }} / 随机基线 {{ selectedPrediction.metrics.backBaselineLogLoss.toFixed(4) }}
            </el-descriptions-item>
            <el-descriptions-item label="前区平均命中">
              {{ selectedPrediction.metrics.frontMeanHits.toFixed(2) }} / 随机基线 {{ selectedPrediction.metrics.frontBaselineHits.toFixed(2) }}
            </el-descriptions-item>
            <el-descriptions-item label="后区平均命中">
              {{ selectedPrediction.metrics.backMeanHits.toFixed(2) }} / 随机基线 {{ selectedPrediction.metrics.backBaselineHits.toFixed(2) }}
            </el-descriptions-item>
          </el-descriptions>

          <el-alert
            v-if="!isResearch && (!selectedPrediction.frontBeatsBaseline || !selectedPrediction.backBeatsBaseline)"
            type="info"
            :closable="false"
            title="该模型的前后区平均命中尚未同时超过随机基线；概率误差单独展示，历史结果不代表未来表现。"
          />

          <div v-if="selectedPrediction.ensembleWeights" class="ensemble-weights">
            <span>前区：逻辑回归 {{ percentage(selectedPrediction.ensembleWeights.frontLogisticWeight) }} / 向量转移 {{ percentage(selectedPrediction.ensembleWeights.frontVectorWeight) }}</span>
            <span>后区：逻辑回归 {{ percentage(selectedPrediction.ensembleWeights.backLogisticWeight) }} / 向量转移 {{ percentage(selectedPrediction.ensembleWeights.backVectorWeight) }}</span>
          </div>
        </el-card>
      </div>
      <RiskDisclaimer :message="result.disclaimer" />
    </div>
  </PageState>
</template>
