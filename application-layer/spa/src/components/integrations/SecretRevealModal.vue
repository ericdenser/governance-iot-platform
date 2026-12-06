<script setup lang="ts">
import { ref, watch } from 'vue'
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'
import { toast } from '@/composables/useToast'

// Shows a freshly issued credential once; the secret only lives in this component's props
const props = defineProps<{ show: boolean; name: string; clientId: string; secret: string }>()
const emit = defineEmits<{ (e: 'close'): void }>()

const copied = ref<'id' | 'secret' | null>(null)
watch(() => props.show, () => { copied.value = null })

const copy = async (what: 'id' | 'secret', value: string) => {
  try {
    await navigator.clipboard.writeText(value)
    copied.value = what
  } catch {
    toast.error('Não foi possível copiar. Selecione o texto e copie manualmente.')
  }
}
</script>

<template>
  <AppModal :show="show" size="md" :title="`Credencial de ${name}`" @close="emit('close')">
    <div class="reveal">
      <p class="warn" role="note">
        Copie o secret agora. Ele não será mostrado de novo; se perder, troque o secret e atualize o projeto.
      </p>

      <div class="credential">
        <div class="cred-row">
          <span class="cred-label">Client ID</span>
          <code class="cred-value">{{ clientId }}</code>
          <AppButton size="sm" variant="secondary" @click="copy('id', clientId)">{{ copied === 'id' ? 'Copiado' : 'Copiar' }}</AppButton>
        </div>
        <div class="cred-row">
          <span class="cred-label">Secret</span>
          <code class="cred-value secret">{{ secret }}</code>
          <AppButton size="sm" variant="primary" @click="copy('secret', secret)">{{ copied === 'secret' ? 'Copiado' : 'Copiar' }}</AppButton>
        </div>
      </div>

      <p class="how">
        O projeto pede o token ao Keycloak com <code>grant_type=client_credentials</code> e estes dois valores,
        e chama o serviço de dados com <code>Authorization: Bearer &lt;token&gt;</code>.
      </p>
    </div>

    <template #footer>
      <AppButton variant="primary" @click="emit('close')">Já guardei o secret</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.reveal { display: flex; flex-direction: column; gap: var(--space-4); }
.warn { margin: 0; padding: var(--space-3) var(--space-4); border-left: 2px solid var(--warning); background: var(--warning-dim); font-size: var(--text-sm); color: var(--text); }

/* The credential reads as one slip: two lines, same columns, the secret louder than the id */
.credential { display: flex; flex-direction: column; border: 1px solid var(--border-strong); border-radius: var(--radius-md); background: var(--panel); }
.cred-row { display: grid; grid-template-columns: 72px minmax(0, 1fr) auto; align-items: center; gap: var(--space-3); padding: var(--space-3) var(--space-4); }
.cred-row + .cred-row { border-top: 1px dashed var(--border-strong); }
.cred-label { font-size: var(--text-xs); color: var(--text-muted); }
.cred-value { font-family: var(--font-mono); font-size: var(--text-sm); color: var(--text-secondary); overflow-wrap: anywhere; user-select: all; }
.cred-value.secret { font-size: var(--text-md); color: var(--text); letter-spacing: 0.02em; }

.how { margin: 0; font-size: var(--text-xs); color: var(--text-muted); line-height: 1.6; max-width: 64ch; }
.how code { font-family: var(--font-mono); color: var(--text-secondary); }

@media (max-width: 560px) {
  .cred-row { grid-template-columns: minmax(0, 1fr) auto; }
  .cred-label { grid-column: 1 / -1; }
}
</style>
