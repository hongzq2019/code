import { client, unwrap } from './client'
import type { ApiEnvelope } from '../types/api'
import type { PredictionResult, ResearchPredictionResult } from '../types/prediction'

/** 获取同一生效批次生成的五种下一期开奖预测。 */
export async function createPrediction(): Promise<PredictionResult> {
  const response = await client.post<ApiEnvelope<PredictionResult>>('/api/v1/dlt/predictions', {})
  return unwrap(response)
}

/** 使用完整来源批次的固定参数生成未验收的研究参考号码。 */
export async function createReferencePrediction(): Promise<ResearchPredictionResult> {
  const response = await client.post<ApiEnvelope<ResearchPredictionResult>>('/api/v1/dlt/predictions/reference', {})
  return unwrap(response)
}
