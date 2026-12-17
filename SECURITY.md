# Security

This module holds the encryption of Tossling, so security reports are welcome and handled first.

## Reporting a vulnerability

Please do not open a public issue. Use [private vulnerability reporting](https://github.com/Tossling/tossling-protocol/security/advisories/new)
(the «Report a vulnerability» button on the Security tab) and include what you found, how to reproduce it and what an
attacker gains.

## Scope

Room keys and invites, AES-256-GCM messages and attachments (TSY2), the X25519 sealed rekey, message replays, and the
server client that carries room tokens.

Only the latest commit on `main` gets security fixes.
