# Backend — Accounts

Responsável apenas por:
- Cadastro mínimo de usuário/dispositivo (`@handle` e `userId`).
- Publicação e atualização de pacotes de chaves **públicas** (equivalente a `PreKeyBundle` do protocolo Signal).
- Consulta do bundle público de um destinatário antes de iniciar uma conversa E2EE.

## Endpoints sugeridos (REST/HTTPS)
- `POST /v1/accounts` — registra identidade pública do dispositivo.
- `GET /v1/accounts/{handle}` — resolve `@handle` para `userId` e bundle público.
- `POST /v1/accounts/{userId}/prekeys` — repõe chaves públicas descartáveis (one-time prekeys).

## Garantias de privacidade
- Nenhuma chave privada é enviada ou armazenada aqui.
- Recomenda-se exigir autenticação por assinatura do dispositivo em atualizações de chave.
