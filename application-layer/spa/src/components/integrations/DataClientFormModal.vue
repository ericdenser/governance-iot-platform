<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'
import { dataClientsApi } from '@/services/dataClients'
import { errorMessage } from '@/utils/errors'
import type { DataClientCreatedDTO, DataClientDTO, DeviceGroupResponseDTO } from '@/types/models'

// Creates a data client, or changes which groups an existing one reads
const props = defineProps<{ show: boolean; client: DataClientDTO | null; groups: DeviceGroupResponseDTO[] }>()
const emit = defineEmits<{
  (e: 'close'): void
  (e: 'created', c: DataClientCreatedDTO): void
  (e: 'updated', c: DataClientDTO): void
}>()

const editing = computed(() => props.client !== null)
const name = ref('')
const picked = ref<string[]>([])
const filter = ref('')
const error = ref('')
const saving = ref(false)

watch(() => props.show, open => {
  if (!open) return
  name.value = props.client?.name ?? ''
  picked.value = props.client?.groups.map(g => g.groupId) ?? []
  filter.value = ''
  error.value = ''
})

const visibleGroups = computed(() => {
  const q = filter.value.trim().toLowerCase()
  return q ? props.groups.filter(g => g.name.toLowerCase().includes(q)) : props.groups
})

const save = async () => {
  error.value = ''
  if (!editing.value && name.value.trim().length < 3) { error.value = 'Dê um nome com ao menos 3 caracteres.'; return }
  if (!picked.value.length) { error.value = 'Escolha ao menos um grupo.'; return }
  saving.value = true
  try {
    if (props.client) {
      const r = await dataClientsApi.updateGroups(props.client.clientId, picked.value)
      emit('updated', r.data)
    } else {
      const r = await dataClientsApi.create(name.value.trim(), picked.value)
      emit('created', r.data)
    }
  } catch (e: unknown) {
    error.value = errorMessage(e, 'Não foi possível salvar o cliente de dados.')
  } finally { saving.value = false }
}
</script>

<template>
  <AppModal :show="show" size="md" :title="editing ? `Grupos de ${client?.name}` : 'Novo cliente de dados'" @close="emit('close')">
    <form class="dc-form" @submit.prevent="save">
      <div v-if="!editing" class="form-group">
        <label for="dc-name">Nome</label>
        <input id="dc-name" v-model="name" class="field" maxlength="100" placeholder="ex: Estação meteorológica, BFF" />
        <small class="hint">Para você reconhecer o projeto. O identificador técnico é gerado a partir dele.</small>
      </div>

      <fieldset class="form-group">
        <legend>Grupos que ele lê</legend>
        <small class="hint">O projeto enxerga apenas os devices destes grupos, inclusive os que entrarem depois.</small>
        <input v-if="groups.length > 6" v-model="filter" class="field" placeholder="Filtrar grupos" aria-label="Filtrar grupos" />
        <ul class="group-list">
          <li v-for="g in visibleGroups" :key="g.groupId">
            <label class="group">
              <input v-model="picked" type="checkbox" :value="g.groupId" />
              <span class="group-name">{{ g.name }}</span>
              <span v-if="g.description" class="group-desc">{{ g.description }}</span>
            </label>
          </li>
        </ul>
        <small v-if="!groups.length" class="hint">Nenhum grupo cadastrado. Crie o grupo do projeto na tela Grupos antes.</small>
      </fieldset>

      <p v-if="error" class="error" role="alert">{{ error }}</p>
    </form>

    <template #footer>
      <AppButton variant="ghost" @click="emit('close')">Cancelar</AppButton>
      <AppButton variant="primary" :loading="saving" @click="save">{{ editing ? 'Salvar grupos' : 'Criar cliente de dados' }}</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.dc-form { display: flex; flex-direction: column; gap: var(--space-5); }
.form-group { display: flex; flex-direction: column; gap: var(--space-2); min-width: 0; border: none; padding: 0; }
.form-group > label, legend { font-size: var(--text-sm); color: var(--text-secondary); padding: 0; }
.hint { font-size: var(--text-xs); color: var(--text-muted); max-width: 60ch; }
.error { margin: 0; color: var(--danger); font-size: var(--text-sm); }

.group-list { list-style: none; display: flex; flex-direction: column; gap: 2px; max-height: 280px; overflow-y: auto; }
.group {
  display: grid; grid-template-columns: auto minmax(0, 1fr); column-gap: var(--space-3); align-items: baseline;
  padding: var(--space-2) var(--space-3); border-radius: var(--radius-sm); cursor: pointer;
  transition: background-color var(--transition);
}
.group:hover { background: var(--panel); }
.group input { align-self: center; }
.group-name { font-size: var(--text-sm); color: var(--text); }
.group-desc { grid-column: 2; font-size: var(--text-xs); color: var(--text-muted); }
</style>
