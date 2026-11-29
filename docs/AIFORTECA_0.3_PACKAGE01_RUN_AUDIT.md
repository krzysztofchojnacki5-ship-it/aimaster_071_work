# AiFORTeca 0.3 — pakiet 1: audyt dokładnego przebiegu MASTER

Data: 2026-11-29  
Gałąź: `work/aiforteca-0.3-agent-runtime`  
Baza: `e2adf3f69478810f449c65c1a3704e06191118a5` (stabilna linia 0.2)

## Zakres implementacji

1. Dodano `MasterRunAuditReport` — czysty, tylko-do-odczytu read-model dla dokładnego `taskId + runId`.
2. Dodano kontrolę integralności wyników: brak raportu, duplikat agenta, agent spoza przydziału, nieobsługiwany status, rozjazd statusu zadania i wyników.
3. Dodano izolowany ślad aktywności agenta z provider/model; zdarzenia z innych zadań i przebiegów nie są mieszane.
4. Dodano kontrolę skrzynki handoff: dokładny task/run, uczestnicy muszą należeć do przydzielonego zespołu, nierozstrzygnięte PENDING/CLAIMED są liczone jawnie.
5. Dodano testy regresyjne obejmujące kompletne i niekompletne wykonanie, niedostępny magazyn, runId mismatch, obcego agenta, duplikat, nieprawidłowy status, izolację handoff/activity i niespójny status RUNNING.
6. W Centrum Zadań dodano akcję „AUDYT PRZEBIEGU”, otwierającą czytelny raport z możliwością skopiowania.
7. Rozwojowa konfiguracja Androida zmieniona na `versionName=0.3`, `versionCode=4`. Stabilna gałąź 0.2 nie została zmieniona.

## Commity

- `bbdb6b5088809215b4e4e812c84950517fb50286` — read-model audytu przebiegu.
- `3dd5e3a61ac5ce4f1fc8d96b9d8774e1eaf163d3` — testy audytu.
- `f4a5f28419a96ce65311a26463190c625a998676` — ślad aktywności dokładnego przebiegu.
- `824922fba3956e4390b73fe140675140dbe4d5e8` — test izolacji śladu aktywności.
- `5b0924872b9b629aab9d79254961f3f7baa3a40c` — UI raportu audytu w Centrum Zadań.
- `46e50d83c2636c9e8c5fcc921678fc9fa91477f0` — wersja rozwojowa 0.3 / versionCode 4.

## Status weryfikacji

- Implementacja i testy zostały zapisane w osobnej gałęzi.
- CI dla końcowego SHA pakietu nie jest jeszcze potwierdzone.
- Nie twierdzić, że testy lub APK przeszły.
- Następny krok: kontrola końcowego HEAD, uruchomienie/odczyt wszystkich workflowów, analiza logów i raportu XML. Jeśli błąd — poprawić przyczynę w tej gałęzi i ponowić pełną weryfikację.
