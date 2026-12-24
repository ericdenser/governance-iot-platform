<script setup lang="ts">
import { computed, ref } from 'vue'
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'

const props = defineProps<{ targetCount: number }>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'confirm', platform: { mqtt_uri: string; keycloak_url: string; realm: string }): void
}>()

const mqttUri = ref('')
const keycloakUrl = ref('')
const realm = ref('IOT-REALM')
const typedHost = ref('')
const error = ref('')

const clean = (url: string) => url.trim().replace(/\/+$/, '')

// Same limits the govApi and the device check
const validUrl = (url: string, schemes: string) =>
  url.length <= 200 && new RegExp(`^(${schemes})://[^\\s"\\\\:/][^\\s"\\\\]*$`).test(url)

const newHost = computed(() => /^[a-z]+:\/\/([^/:]+)/.exec(clean(mqttUri.value))?.[1] ?? '')

const confirm = () => {
  const mqtt = clean(mqttUri.value)
  const keycloak = clean(keycloakUrl.value)
  if (!validUrl(mqtt, 'mqtt|mqtts|ws|wss')) {
    // nosemgrep: javascript.lang.security.detect-insecure-websocket.detect-insecure-websocket -- text only, no connection
    error.value = 'O broker precisa começar com mqtt://, mqtts://, ws:// ou wss:// e ter o endereço, sem espaços.'
    return
  }
  if (!validUrl(keycloak, 'http|https')) {
    error.value = 'O Keycloak precisa começar com http:// ou https:// e ter o endereço, sem espaços.'
    return
  }
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(realm.value)) {
    error.value = 'O realm aceita letras, números, ponto, hífen e sublinhado.'
    return
  }
  if (typedHost.value.trim() !== newHost.value) {
    error.value = `Digite ${newHost.value} para confirmar.`
    return
  }
  emit('confirm', { mqtt_uri: mqtt, keycloak_url: keycloak, realm: realm.value })
}
</script>

<template>
  <AppModal size="md" title="Mudar de plataforma" @close="emit('close')">
    <p class="modal-hint">
      O device reinicia e testa o endereço novo. Se não conseguir o token ou o broker em 2 minutos, volta sozinho
      para esta plataforma e avisa. Se conseguir, passa a responder só à plataforma nova.
    </p>
    <p class="modal-hint">
      O cadastro do device (client e segredo no Keycloak) já precisa existir no endereço novo.
    </p>
    <p class="modal-hint mono">{{ props.targetCount }} device(s) alvo</p>
    <p v-if="props.targetCount > 1" class="warn">Teste primeiro com um device só.</p>

    <div class="form-group">
      <label for="plat-mqtt">Broker MQTT</label>
      <input id="plat-mqtt" v-model="mqttUri" class="field" autocomplete="off" maxlength="200" placeholder="mqtts://broker.exemplo.com:8883" />
    </div>
    <div class="form-group">
      <label for="plat-kc">Keycloak</label>
      <input id="plat-kc" v-model="keycloakUrl" class="field" autocomplete="off" maxlength="200" placeholder="https://auth.exemplo.com" />
    </div>
    <div class="form-group">
      <label for="plat-realm">Realm</label>
      <input id="plat-realm" v-model="realm" class="field" autocomplete="off" maxlength="64" />
    </div>
    <div v-if="newHost" class="form-group">
      <label for="plat-host">Digite <strong>{{ newHost }}</strong> para confirmar</label>
      <input id="plat-host" v-model="typedHost" class="field" autocomplete="off" @keydown.enter="confirm" />
    </div>
    <p v-if="error" class="field-error">{{ error }}</p>

    <template #footer>
      <AppButton variant="ghost" @click="emit('close')">Cancelar</AppButton>
      <AppButton variant="danger" @click="confirm">Mudar de plataforma</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.modal-hint { font-size: var(--text-sm); color: var(--text-muted); margin: 0; }
.modal-hint.mono { font-size: var(--text-xs); }
.warn { font-size: var(--text-sm); color: var(--warning); margin: 0; }
.form-group { display: flex; flex-direction: column; gap: var(--space-2); }
.form-group label { font-size: var(--text-sm); color: var(--text-muted); }
.form-group strong { color: var(--text); }
</style>
