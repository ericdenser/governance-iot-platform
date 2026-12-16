<script setup lang="ts">
import { ref } from 'vue'
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'

defineProps<{ targetCount: number }>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'confirm', network: { ssid: string; password: string }): void
}>()

const ssid = ref('')
const password = ref('')
const showPass = ref(false)
const error = ref('')

// Same limits the device checks: SSID 1-32 bytes, password empty (open network) or 8-63 chars
const confirm = () => {
  const bytes = new TextEncoder().encode(ssid.value).length
  if (bytes < 1 || bytes > 32) {
    error.value = 'O nome da rede precisa ter de 1 a 32 bytes.'
    return
  }
  const p = password.value
  if (p.length > 0 && (p.length < 8 || p.length > 63)) {
    error.value = 'A senha precisa ter de 8 a 63 caracteres. Deixe vazia para rede aberta.'
    return
  }
  emit('confirm', { ssid: ssid.value, password: p })
}
</script>

<template>
  <AppModal size="md" title="Definir Wi-Fi reserva" @close="emit('close')">
    <p class="modal-hint">Grava a rede reserva. O device continua na rede atual.</p>
    <p class="modal-hint mono">{{ targetCount }} device(s) alvo</p>

    <div class="form-group">
      <label for="wifi-set-ssid">Nome da rede (SSID)</label>
      <input id="wifi-set-ssid" v-model="ssid" class="field" autocomplete="off" maxlength="32" />
    </div>
    <div class="form-group">
      <label for="wifi-set-pass">Senha <span class="text-muted">(vazia para rede aberta)</span></label>
      <div class="pass-row">
        <input id="wifi-set-pass" v-model="password" :type="showPass ? 'text' : 'password'" class="field"
          autocomplete="new-password" maxlength="63" @keydown.enter="confirm" />
        <AppButton variant="ghost" size="sm" @click="showPass = !showPass">{{ showPass ? 'Ocultar' : 'Mostrar' }}</AppButton>
      </div>
      <span class="field-hint">A senha vai só para o device. A plataforma guarda apenas o nome da rede.</span>
    </div>
    <p v-if="error" class="field-error">{{ error }}</p>

    <template #footer>
      <AppButton variant="ghost" @click="emit('close')">Cancelar</AppButton>
      <AppButton variant="primary" @click="confirm">Gravar rede reserva</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.modal-hint { font-size: var(--text-sm); color: var(--text-muted); margin: 0; }
.modal-hint.mono { font-size: var(--text-xs); }
.form-group { display: flex; flex-direction: column; gap: var(--space-2); }
.form-group label { font-size: var(--text-sm); color: var(--text-muted); }
.pass-row { display: flex; gap: var(--space-2); align-items: center; }
.pass-row .field { flex: 1; }
.field-hint { font-size: var(--text-xs); color: var(--text-muted); }
</style>
