# Arquitetura do ChatMesh (MVP)

Este documento descreve a estrutura inicial do projeto Android em Kotlin e o roadmap evolutivo do **ChatMesh**.

## 1. Objetivo do MVP (Fase 1)
Entregar uma base pequena, clara e extensível para:
- Cadastro e identidade local do dispositivo.
- Lista de conversas individuais (1:1).
- Envio e recebimento de mensagens de texto com arquitetura preparada para criptografia ponta a ponta (E2EE).
- Servidor atuar apenas como **fila temporária (relay)** de envelopes cifrados quando o destinatário estiver offline, sem tentar ler o conteúdo.

## 2. Estrutura de módulos
```text
chat-mesh/
├── app/                    # Telas raiz, navegação Compose e AppContainer
├── core/
│   ├── model/              # Usuários, identidade, conversas, mensagens e envelopes
│   ├── crypto/             # Contrato CryptoEngine e adaptador placeholder (não-produtivo)
│   ├── network/            # Interfaces RelayClient e PeerDiscovery (futuro P2P)
│   └── storage/            # Interface LocalStore e fila de mensagens offline
├── features/
│   ├── login/              # Cadastro e identidade do dispositivo
│   ├── conversations/      # Lista de conversas e criação de novo contato
│   ├── chat/               # Envio/recebimento 1:1 com status de entrega
│   └── settings/           # Privacidade, rede, bateria e toggle P2P futuro
├── backend/
│   ├── accounts/           # Contratos de contas e chaves públicas
│   └── delivery/           # Contratos de entrega temporária (TTL + ACK)
└── docs/
    └── architecture.md
```

## 3. Fluxo de envio no MVP
```text
ChatScreen -> AppContainer.sendMessage()
  1. Salva mensagem localmente com status QUEUED
  2. Busca chave pública do destinatário em RelayClient
  3. Cifra o texto via CryptoEngine (local, no aparelho)
  4. Cria EncryptedEnvelope opaco com TTL
  5. Enfileira em LocalStore (fila offline)
  6. Envia ao RelayClient -> remove da fila local -> status SENT_TO_RELAY
  7. Após ACK do destinatário -> relay apaga o envelope -> status DELIVERED
```

## 4. Criptografia (Regra Fundamental)
**Não implementar criptografia "do zero".**

Neste esqueleto inicial, `PlaceholderCryptoEngine` existe apenas para permitir testar a navegação e o fluxo de estados sem fingir segurança real. Para produção:
1. Substitua `PlaceholderCryptoEngine` por uma implementação baseada em **Signal Protocol (`libsignal-android`)**, **MLS** ou biblioteca auditada equivalente.
2. Armazene chaves privadas no **Android Keystore** (ou cofre protegido por hardware).
3. Persista o banco local com **Room + SQLCipher**.
4. Implemente verificação visual de impressão digital / safety number entre contatos.

## 5. Roadmap
- **Fase 1 (Atual):** MVP com cadastro, conversas 1:1, mensagens de texto, relay temporário e configurações de privacidade/bateria/dados.
- **Fase 2:** Compartilhamento de arquivos cifrados (chunks com hash de integridade e upload temporário separado do relay de texto).
- **Fase 3:** Encaminhamento opcional em malha P2P entre aparelhos próximos (`PeerDiscovery` via BLE / Wi-Fi Direct / Nearby Connections), **sempre** com consentimento explícito do usuário, limite de saltos (`maxHopCount`), respeito à bateria e controle de dados móveis.
