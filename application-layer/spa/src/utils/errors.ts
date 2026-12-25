import type { ApiErrorResponse } from '@/types/errors'

type AxiosLike = {
  response?: { status?: number; headers?: Record<string, unknown>; data?: ApiErrorResponse | { error?: ApiErrorResponse['error'] } | unknown }
  message?: string
}

function extractError(e: unknown): ApiErrorResponse['error'] | null {
  const err = e as AxiosLike
  const data = err?.response?.data as { error?: ApiErrorResponse['error'] } | undefined
  return data?.error ?? null
}

// Only for our failures (5xx): the code finds the request in the logs. A 4xx message already says what to fix.
function supportCode(e: unknown): string {
  const response = (e as AxiosLike)?.response
  const id = response?.headers?.['x-request-id']
  return response?.status && response.status >= 500 && typeof id === 'string' ? ` (código ${id})` : ''
}

export function errorMessage(e: unknown, fallback = 'Erro inesperado.'): string {
  return describe(e, fallback) + supportCode(e)
}

function describe(e: unknown, fallback: string): string {
  const apiError = extractError(e)
  if (apiError) {
    if (apiError.fieldErrors && Object.keys(apiError.fieldErrors).length > 0) {
      return Object.entries(apiError.fieldErrors)
        .map(([field, msg]) => `${field}: ${msg}`)
        .join('; ')
    }
    if (apiError.message) return apiError.message
  }
  const err = e as AxiosLike
  // answers written by the BFF itself
  const own = (err?.response?.data as { erro?: unknown } | undefined)?.erro
  if (typeof own === 'string') return own
  return err?.message ?? fallback
}

export function errorCode(e: unknown): string | null {
  return extractError(e)?.code ?? null
}

export async function errorMessageFromBlob(e: unknown, fallback = 'Erro inesperado.'): Promise<string> {
  const err = e as { response?: { data?: unknown }; message?: string }
  const data = err?.response?.data
  if (data instanceof Blob) {
    try {
      const text = await data.text()
      const parsed = JSON.parse(text) as { error?: ApiErrorResponse['error']; message?: string }
      return (parsed?.error?.message ?? parsed?.message ?? fallback) + supportCode(e)
    } catch {
      return fallback + supportCode(e)
    }
  }
  return errorMessage(e, fallback)
}
