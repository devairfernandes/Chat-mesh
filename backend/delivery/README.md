# Backend — Delivery (Relay Temporário)

Responsável apenas por entrega temporária de mensagens cifradas quando o destinatário estiver offline.

## Endpoints sugeridos (REST/HTTPS ou WebSocket)
- `POST /v1/delivery/envelopes` — enfileira um envelope cifrado opaco com TTL.
- `GET /v1/delivery/envelopes?recipientId=...` — busca envelopes pendentes para o destinatário.
- `POST /v1/delivery/ack` — confirma recebimento e apaga os envelopes entregues.

## Regras operacionais
- O servidor **não** possui chaves de decifragem.
- Aplicar TTL padrão (ex.: 24h a 7 dias) e limpeza periódica de envelopes expirados.
- Limitar tamanho máximo de payload no MVP (somente texto; anexos entram na Fase 2).
- Evitar registrar conteúdo de envelopes em logs.
