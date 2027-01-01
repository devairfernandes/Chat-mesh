# Arquitetura do ChatMesh (v1.0.0)

Este documento descreve a arquitetura atual do **ChatMesh** (Android Kotlin + Jetpack Compose + relay Node.js/SQLite).

## 1. Recursos implementados
- **Identidade local protegida:** par de chaves **EC P-256** (`secp256r1`). A chave privada é cifrada em repouso pelo **Android Keystore (AES-256-GCM)** em `KeystoreVault` antes de ser salva localmente.
- **Criptografia ponta a ponta (E2EE v1):** acordo de chaves **ECDH P-256**, derivação **HKDF-SHA256 (RFC 5869)** e cifragem autenticada **AES-256-GCM** (`E2eeCryptoEngine`, validada por testes unitários JUnit).
- **Relay autenticado e enxuto (`backend/server.js`):**
  - Armazenamento em **SQLite nativo (`node:sqlite`, WAL)** com migração automática do JSON legado.
  - Autenticação obrigatória por assinatura **ECDSA (`SHA256withECDSA`)** + proteção anti-replay (`±5 min`).
  - Proteção contra tomada de `@handle` (`409 HANDLE_ALREADY_TAKEN`) e listagem pública desativada por padrão (`ALLOW_DIRECTORY_LIST=false`).
  - Rate limiting por IP, headers de segurança e expiração automática de contas inativas (`ACCOUNT_TTL_HOURS=24`).
- **Tempo real (SSE) e recibos (`✓` / `✓✓`):** `GET /v1/delivery/stream` entrega mensagens instantaneamente e notifica o remetente quando o destinatário envia `ACK` (removendo o envelope do servidor).
- **Mídia leve cifrada:** fotos redimensionadas/comprimidas (JPEG ≤ `75 KB`) e áudios curtos (`AAC/M4A 24 kbps`, máx. 15s) cifrados dentro do envelope E2EE v1 e apagados da VPS no `ACK`.
- **Mensagens temporárias (`⏱`):** timer embutido dentro do texto cifrado E2EE (`30s`, `5 min`, `1h`, `24h`) com contagem regressiva ao vivo e limpeza automática nos dois aparelhos.
- **Notificações:** canal `IMPORTANCE_HIGH` com ícone vetorial monocromático (`ic_notification.xml`) e abertura direta na conversa.
- **Visual e branding:** ícone adaptativo (`mipmap-anydpi-v26`), logo na tela de login, tema esmeralda `#0F6B5D` e modo escuro calibrado (`values-night/themes.xml`).

## 2. Estrutura de módulos
```text
Chat-mesh/
├── app/                    # Navegação, KeystoreVault, HttpRelayClient, Notifications, Storage
├── core/
│   ├── model/              # Modelos compartilhados (User, Conversation, Message, Envelope, MeshSettings)
│   ├── crypto/             # E2eeCryptoEngine (ECDH P-256 + HKDF-SHA256 + AES-256-GCM + ECDSA) + testes JUnit
│   ├── network/            # Interfaces RelayClient e PeerDiscovery (Fase 3)
│   └── storage/            # Contrato LocalStore e fila offline
├── features/
│   ├── login/              # Cadastro e identidade do dispositivo
│   ├── conversations/      # Lista de conversas e busca por @usuario
│   ├── chat/               # Texto, fotos leves, áudio curto, ✓✓, ⏱ e apagar conversa
│   └── settings/           # Privacidade, autodestruição, rede, bateria e toggle P2P futuro
├── backend/
│   └── server.js           # Relay Node.js 24 + SQLite (WAL) + SSE + ECDSA + rate limit
└── docs/
    └── architecture.md
```

## 3. Próximos passos pós-v1.0
1. **FCM (Firebase Cloud Messaging):** notificações mesmo quando o Android/MIUI encerrar o processo em segundo plano.
2. **Room + SQLCipher:** migrar histórico local de `SharedPreferences` JSON para banco relacional cifrado.
3. **Signal Protocol (`libsignal-android` / Double Ratchet):** adicionar *forward secrecy* por mensagem.
4. **Malha P2P local (`PeerDiscovery`):** Bluetooth LE / Wi-Fi Direct com consentimento explícito e controles de bateria/dados móveis.
