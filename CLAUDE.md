# Klipp för Android

Läs [överlämningen från Codex](OVERLAMNING-KLIPP.md) innan du fortsätter arbetet. Den täcker test527–574, byggsteg, testresultat, öppna fel och en filförteckning.

Arbetet finns i lokala Git-arbetskopior med ospårade filer. Tre Rust-filer skiljer sig mellan Android Studio och trädet som byggde test574. Jämför dem före synkning. Nästa öppna kontroll gäller helskärmsläget på Vivo.

**Före varje commit och push:** gå igenom [BEFORE_COMMIT.md](BEFORE_COMMIT.md) punkt för punkt. Spärren `tools/release/private_check.py` får aldrig kringgås (`--no-verify`).
