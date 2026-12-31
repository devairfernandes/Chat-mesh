# ChatMesh

[![Release](https://img.shields.io/badge/APK-v0.3.0%20E2EE-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/devairfernandes/Chat-mesh/releases/download/v0.3.0/ChatMesh-v0.3.0-debug.apk)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Android](https://img.shields.io/badge/Android-API%2026%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com/)
[![Node.js](https://img.shields.io/badge/Relay-Node.js%2020%2B-10b981?style=for-the-badge&logo=node.js&logoColor=white)](https://nodejs.org/)
[![Status](https://img.shields.io/badge/Status-MVP%20%2F%20Alpha-f59e0b?style=for-the-badge)](#o-que-já-está-pronto)

Estrutura inicial de um app Android em Kotlin (Jetpack Compose + Material 3) para mensagens individuais com foco em privacidade e evolução gradual para malha P2P.

> **📲 Download direto (Android API 26+):** [Baixar `ChatMesh-v0.3.0-debug.apk` (16,6 MB)](https://github.com/devairfernandes/Chat-mesh/releases/download/v0.3.0/ChatMesh-v0.3.0-debug.apk) · [Ver página da Release `v0.3.0`](https://github.com/devairfernandes/Chat-mesh/releases/tag/v0.3.0)

## O que já está pronto
- Projeto multi-módulo Gradle (`app`, `core/*`, `features/*`).
- Telas do MVP em Jetpack Compose:
  - **Login:** criação da identidade local do dispositivo (`@usuario`).
  - **Conversas:** lista de conversas 1:1 com modal para nova conversa.
  - **Chat:** envio de mensagens com status (`Na fila`, `No relay`, `Entregue`) e aviso de criptografia.
  - **Configurações:** privacidade, dados móveis, bateria e opção futura de malha P2P (desabilitada no MVP).
- Contratos de backend (`backend/accounts` e `backend/delivery`).
- Documentação em [`docs/architecture.md`](docs/architecture.md).

> **Criptografia (`core/crypto`):** agora inclui `E2eeCryptoEngine` com primitivas padronizadas JCA/BoringSSL (**ECDH P-256 + HKDF-SHA256 + AES-256-GCM + ECDSA SHA256withECDSA**) e testes unitários. Para endurecimento futuro de produção, o roadmap prevê Android Keystore, Room + SQLCipher e evolução para Signal Protocol / MLS.

## Como abrir e rodar
1. Abra a pasta `Chat-mesh` no **Android Studio**.
2. Aguarde a sincronização do Gradle (JDK 21 / Android SDK 36).
3. Execute a configuração `:app` em um emulador ou dispositivo Android (API 26+).

## Relay Backend (opcional / Docker)
```bash
cd backend
docker compose up -d --build
# ou com Node.js 20+:
node server.js
```

---

## Apoie o projeto ☕

Se o **ChatMesh** te interessou ou ajudou, considere apoiar a evolução contínua do projeto via **PIX**:

<p align="left">
  <img src="./assets/pix-qr.png" alt="QR Code PIX — contato@sentineldns.net" width="210" />
</p>

- **Chave PIX (e-mail):** `contato@sentineldns.net`
- **Favorecido:** Devair Fernandes

**PIX Copia e Cola:**

```text
00020126660014br.gov.bcb.pix0123contato@sentineldns.net0217Apoio Open Source5204000053039865802BR5916DEVAIR FERNANDES6006BRASIL62070503***6304E6AC
```
