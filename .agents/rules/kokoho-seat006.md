# Kokoho Hub Seat-006 Automation Credential

When querying or managing authenticated Kokoho Hub endpoints (`/v1/issues`, `/v1/bugs`, `/v1/admin/*`, `/v1/witness/review`, etc.) on either production (`https://kokoho.tucsoncommunity.online`) or staging (`https://kokoho-next.tucsoncommunity.online`), ALWAYS use the official Seat-006 (`Automation`, `OWNER`) DPAPI wallet CLI:

```powershell
cd C:\projects\TCO-guests\kokoho-hub
node tools/kokoho_wallet.mjs request GET "/v1/issues?limit=50"
node tools/kokoho_wallet.mjs request GET "/v1/bugs?status=ALL&limit=50"
# Add --base-url https://kokoho-next.tucsoncommunity.online for staging
```

Never attempt to decrypt SRK-sealed SQLite rows manually, and never print raw wallet tokens or keys.
