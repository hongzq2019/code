<script setup lang="ts">
/** 管理员数据同步页：独立控制官方采集和五模型手动重训。 */
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getTrainingStatus, retrainModels, runDltSync } from '../api/admin'
import { toUserMessage } from '../api/client'
import type { SyncResult, TrainingRunResult, TrainingTaskStatus } from '../types/admin'

const pageCount = ref(30)
const syncResult = ref<SyncResult>()
const syncing = ref(false)
const syncError = ref('')
const trainingResult = ref<TrainingRunResult>()
const trainingError = ref('')
const trainingTask = ref<TrainingTaskStatus>()
const trainingStarting = ref(false)
const trainingChecking = ref(false)
const trainingStatusUnknown = ref(true)
const training = computed(() => trainingStarting.value || !!trainingTask.value?.running || !!trainingTask.value?.queued)
const trainingDisabled = computed(() => training.value || trainingChecking.value || trainingStatusUnknown.value)
const trainingStatusMessage = computed(() => {
  if (trainingTask.value?.running) {
    return `模型训练进行中，已运行 ${trainingTask.value.elapsedSeconds} 秒${trainingTask.value.queued ? '，另有训练等待执行' : ''}`
  }
  return trainingTask.value?.queued ? '模型训练已排队，等待执行' : '正在提交训练请求'
})

let trainingPoll: ReturnType<typeof setTimeout> | undefined
let trainingRead = 0
let trainingEpoch = 0
let unmounted = false

function cancelTrainingPoll(): void {
  if (trainingPoll !== undefined) clearTimeout(trainingPoll)
  trainingPoll = undefined
}

/** 结果只以最新的只读状态为准，忙碌响应和旧请求都不能宣布完成。 */
async function refreshTrainingStatus(postError = ''): Promise<void> {
  if (unmounted) return
  cancelTrainingPoll()
  const epoch = trainingEpoch
  const read = ++trainingRead
  const current = () => !unmounted && epoch === trainingEpoch && read === trainingRead
  trainingChecking.value = true
  try {
    const task = await getTrainingStatus()
    if (!current()) return
    trainingTask.value = task
    trainingStatusUnknown.value = false
    if (task.running || task.queued) {
      trainingStarting.value = false
      trainingResult.value = undefined
      trainingError.value = ''
    } else if (!trainingStarting.value) {
      trainingResult.value = task.lastResult ?? undefined
      trainingError.value = postError
    }
  } catch (error) {
    if (!current()) return
    trainingStatusUnknown.value = true
    trainingResult.value = undefined
    trainingError.value = `无法确认训练状态，将继续查询：${toUserMessage(error)}`
  } finally {
    if (current()) {
      trainingChecking.value = false
      if (training.value || trainingStatusUnknown.value) {
        trainingPoll = setTimeout(() => { void refreshTrainingStatus() }, 2000)
      }
    }
  }
}

onMounted(() => { void refreshTrainingStatus() })
onUnmounted(() => {
  unmounted = true
  trainingEpoch += 1
  trainingRead += 1
  cancelTrainingPoll()
})

const modelNames = {
  LOGISTIC_REGRESSION: '逻辑回归',
  VECTOR_TRANSITION: '向量转移',
  DYNAMIC_ENSEMBLE: '动态集成',
  DECAYED_FREQUENCY: '历史正态分布',
  FREQUENCY_SIMILARITY: '高频相似融合',
} as const

function windowLabel(window: number): string {
  return window === 0 ? '全历史' : `${window} 期`
}

function rejectionLabel(reason: string): string {
  let label = reason
  for (const [type, name] of Object.entries(modelNames)) label = label.split(type).join(name)
  return label
}

/** 按管理员指定页数执行一次采集与向量同步。 */
async function sync(): Promise<void> {
  syncing.value = true
  syncError.value = ''
  syncResult.value = undefined
  try {
    syncResult.value = await runDltSync(pageCount.value)
  } catch (error) {
    syncError.value = toUserMessage(error)
  } finally {
    syncing.value = false
    // 开奖同步可能已触发异步训练，即使同步响应随后失败也要确认任务状态。
    void refreshTrainingStatus()
  }
}

/** 只提交一次训练；长请求返回或断开后，继续通过只读接口确认实际任务。 */
async function retrain(): Promise<void> {
  if (unmounted || trainingDisabled.value) return
  const epoch = ++trainingEpoch
  trainingRead += 1
  cancelTrainingPoll()
  trainingStarting.value = true
  trainingError.value = ''
  trainingResult.value = undefined
  try {
    const request = retrainModels()
    void refreshTrainingStatus()
    await request
    if (unmounted || epoch !== trainingEpoch) return
    trainingStarting.value = false
    await refreshTrainingStatus()
  } catch (error) {
    if (unmounted || epoch !== trainingEpoch) return
    trainingStarting.value = false
    await refreshTrainingStatus(toUserMessage(error))
  }
}
</script>

<template>
  <div class="admin-sync-grid">
    <el-card>
      <template #header>开奖数据同步</template>
      <p>从中国体彩网抓取开奖，写入 PostgreSQL 后同步 Milvus 索引。</p>
      <div class="admin-sync-actions">
        <el-input-number v-model="pageCount" :min="1" :max="100" controls-position="right" />
        <el-button type="primary" :loading="syncing" @click="sync">手动同步开奖</el-button>
      </div>
      <el-alert
        v-if="syncResult"
        :type="syncResult.result === 'SUCCESS' ? 'success' : 'warning'"
        :closable="false"
        :title="syncResult.message"
        :description="`抓取 ${syncResult.fetchedCount} 期，新增或修正 ${syncResult.changedCount} 期`"
      />
      <el-alert v-if="syncError" type="error" :closable="false" :title="syncError" />
    </el-card>

    <el-card>
      <template #header>预测模型训练</template>
      <p>自动比较 29、60、120 期及全历史窗口，再用未参与选参的尾部期数验收。历史正态分布始终使用全部已知历史。</p>
      <p>五模型前后区平均命中均超过随机基线，且不低于全历史控制模型并有改善，才整批启用；历史结果不保证未来表现。</p>
      <el-button type="success" :loading="training" :disabled="trainingDisabled" @click="retrain">自动优化并独立验收</el-button>
      <el-alert v-if="training" type="info" :closable="false" :title="trainingStatusMessage" />
      <el-alert
        v-if="trainingResult"
        :type="trainingResult.status === 'SUCCESS' ? 'success' : 'warning'"
        :closable="false"
        :title="trainingResult.message"
      />
      <el-alert v-if="trainingError" type="error" :closable="false" :title="trainingError" />

      <el-descriptions v-if="trainingResult?.optimization" :column="2" border>
        <el-descriptions-item label="已评估窗口">{{ trainingResult.optimization.evaluatedWindows.map(windowLabel).join('、') }}</el-descriptions-item>
        <el-descriptions-item label="开发段选中窗口">{{ windowLabel(trainingResult.optimization.selectedWindow) }}</el-descriptions-item>
        <el-descriptions-item label="开发数据 / 调参目标">{{ trainingResult.optimization.developmentDrawCount }} / {{ trainingResult.optimization.tuningPeriodCount }} 期</el-descriptions-item>
        <el-descriptions-item label="独立验收段">{{ trainingResult.optimization.holdoutFromIssueNo }} 至 {{ trainingResult.optimization.holdoutThroughIssueNo }}（{{ trainingResult.optimization.holdoutPeriodCount }} 期）</el-descriptions-item>
        <el-descriptions-item label="向量 / 动态平均重合">前区 {{ trainingResult.optimization.frontVectorEnsembleOverlap.toFixed(2) }} 个，后区 {{ trainingResult.optimization.backVectorEnsembleOverlap.toFixed(2) }} 个</el-descriptions-item>
        <el-descriptions-item label="停止原因">{{ trainingResult.optimization.stopReason }}</el-descriptions-item>
      </el-descriptions>
      <el-alert
        v-for="reason in trainingResult?.optimization?.rejectionReasons ?? []"
        :key="reason"
        type="warning"
        :closable="false"
        :title="rejectionLabel(reason)"
      />

      <el-table v-if="trainingResult?.models.length" :data="trainingResult.models">
        <el-table-column label="模型" min-width="110">
          <template #default="scope">{{ modelNames[scope.row.type as keyof typeof modelNames] }}</template>
        </el-table-column>
        <el-table-column prop="trainedThroughIssueNo" label="训练水位" min-width="110" />
        <el-table-column prop="drawCount" label="开奖期数" width="90" />
        <el-table-column prop="sampleCount" label="样本数" width="90" />
        <el-table-column label="前区平均命中 / 随机" min-width="160">
          <template #default="scope">{{ scope.row.metrics.frontMeanHits.toFixed(3) }} / {{ scope.row.metrics.frontBaselineHits.toFixed(3) }}</template>
        </el-table-column>
        <el-table-column label="后区平均命中 / 随机" min-width="160">
          <template #default="scope">{{ scope.row.metrics.backMeanHits.toFixed(3) }} / {{ scope.row.metrics.backBaselineHits.toFixed(3) }}</template>
        </el-table-column>
        <el-table-column v-if="trainingResult?.optimization" label="全历史控制：前 / 后" min-width="165">
          <template #default="scope">
            {{ trainingResult.optimization.controlMetrics[scope.row.type as keyof typeof modelNames]?.frontMeanHits.toFixed(3) }} /
            {{ trainingResult.optimization.controlMetrics[scope.row.type as keyof typeof modelNames]?.backMeanHits.toFixed(3) }}
          </template>
        </el-table-column>
        <el-table-column label="前区 LogLoss" min-width="120">
          <template #default="scope">{{ scope.row.metrics.frontLogLoss.toFixed(4) }}</template>
        </el-table-column>
        <el-table-column label="后区 LogLoss" min-width="120">
          <template #default="scope">{{ scope.row.metrics.backLogLoss.toFixed(4) }}</template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>
