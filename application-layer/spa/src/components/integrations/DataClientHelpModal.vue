<script setup lang="ts">
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'

// Generic how-to for a system consuming the data service with a data client
defineProps<{ show: boolean }>()
const emit = defineEmits<{ (e: 'close'): void }>()

const tokenCall = `curl -X POST <keycloak>/realms/IOT-REALM/protocol/openid-connect/token \\
  -d grant_type=client_credentials \\
  -d client_id=<client_id> \\
  -d client_secret=<secret>`
</script>

<template>
  <AppModal :show="show" size="md" title="Como um sistema usa um cliente de dados" @close="emit('close')">
    <div class="help">
      <p class="lead">
        O cliente de dados é a credencial de um sistema externo para ler, sem usuário logado, os dados dos devices
        dos grupos escolhidos. Serve para qualquer tecnologia que fale OAuth2: um BFF, um serviço de alertas, um script agendado.
      </p>

      <ol class="steps">
        <li>
          <strong>Crie o cliente aqui</strong> escolhendo os grupos. Guarde o <span class="mono">client_id</span> e o secret:
          o secret aparece uma vez só.
        </li>
        <li>
          <strong>Guarde a credencial no servidor</strong> (variável de ambiente ou cofre de segredos).
          Nunca no navegador, num app móvel ou no firmware.
        </li>
        <li>
          <strong>Peça um token ao Keycloak</strong> pelo fluxo <span class="mono">client_credentials</span>:
          <pre class="code"><code>{{ tokenCall }}</code></pre>
          A resposta traz <span class="mono">access_token</span> e <span class="mono">expires_in</span> (300 s).
          Reaproveite o token e peça outro pouco antes de expirar, não um por requisição.
        </li>
        <li>
          <strong>Chame o serviço de dados</strong> com o cabeçalho <span class="mono">Authorization: Bearer &lt;access_token&gt;</span>.
          Ele responde só com os devices dos grupos deste cliente.
        </li>
        <li>
          <strong>Rode o sistema na rede interna do serviço de dados.</strong> Ele não fica exposto na internet;
          o endereço e o acesso à rede são combinados com o administrador da plataforma.
        </li>
      </ol>

      <dl class="notes">
        <div>
          <dt>Trocar secret</dt>
          <dd>O secret antigo para de funcionar na hora. Atualize o sistema antes de pedir o próximo token.</dd>
        </div>
        <div>
          <dt>Revogar</dt>
          <dd>Nenhum token novo é emitido e o serviço de dados recusa o cliente em até 1 s. Não há como reativar; crie outro.</dd>
        </div>
        <div>
          <dt>Páginas para pessoas</dt>
          <dd>Uma página pública pode usar esta credencial pelo servidor dela: tudo o que os grupos do cliente têm fica visível a quem abrir.
            Se cada pessoa só pode ver a parte dela, a página exige login e chama o serviço de dados com o token do usuário.</dd>
        </div>
      </dl>
    </div>

    <template #footer>
      <AppButton variant="primary" @click="emit('close')">Entendi</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.help { display: flex; flex-direction: column; gap: var(--space-4); font-size: var(--text-sm); color: var(--text); line-height: 1.6; }
.lead { margin: 0; color: var(--text-secondary); max-width: 72ch; }
.mono { font-family: var(--font-mono); font-size: 0.95em; }

.steps { margin: 0; padding-left: var(--space-5); display: flex; flex-direction: column; gap: var(--space-3); }
.steps li::marker { color: var(--text-muted); font-weight: 600; }

.code {
  margin: var(--space-2) 0; padding: var(--space-3); overflow-x: auto;
  background: var(--panel); border: 1px solid var(--border); border-radius: var(--radius-sm);
  font-family: var(--font-mono); font-size: var(--text-xs); line-height: 1.5; white-space: pre;
}

.notes { margin: 0; padding-top: var(--space-4); border-top: 1px solid var(--border); display: flex; flex-direction: column; gap: var(--space-3); }
.notes dt { font-weight: 600; }
.notes dd { margin: var(--space-1) 0 0; color: var(--text-secondary); }
</style>
