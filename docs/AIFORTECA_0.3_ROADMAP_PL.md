# AiFORTeca 0.3 — roadmap rozwoju

Status: DEVELOPMENT / osobna gałąź, bez ingerencji w stabilną linię 0.2.

## Cel wydania

AiFORTeca 0.3 ma przejść od rozbudowanego centrum operacyjnego do przewidywalnego środowiska pracy MASTER + zespół agentów. Priorytetem jest prawdziwa współpraca, czytelne dowody wykonania, odporność na przerwania i prosty interfejs dla użytkownika.

## Zasady wydania

- Stabilna gałąź 0.2 i PR #3 pozostają bez zmian.
- Wersja rozwojowa 0.3 używa osobnej gałęzi `work/aiforteca-0.3-agent-runtime`.
- Każdy pakiet: cztery logiczne zmiany kodu, następnie jeden pełny przebieg CI; nie uruchamiać testów po każdej drobnej poprawce.
- Nie oznaczać testów, APK ani builda jako zaliczonych bez wyników CI i artefaktów.
- Nie wysyłać żądań providerów ponownie, jeśli wynik poprzedniego POST jest niejednoznaczny.
- Brak odczytu magazynu oznacza stan nieznany, nigdy pusty.
- Zmiana numeru wersji na 0.3 w tej gałęzi nie oznacza jeszcze gotowości do wydania.

## Obszary funkcjonalne

### 1. Audyt przebiegu MASTER — pierwszy pakiet

- Raport jest ograniczony do dokładnego `taskId + runId`.
- Każdy przypisany agent ma jawny wynik: COMPLETED, FAILED, BLOCKED albo NOT_REPORTED.
- Niezgodności integralności są widoczne: brak wyniku, duplikat, obcy agent, zły status, błędny runId.
- Raport obejmuje aktywność agenta, provider/model, przekazania oraz liczbę nierozstrzygniętych handoffów.
- Użytkownik może otworzyć i skopiować raport bez ujawniania sekretów.
- Brak danych z kolejki lub skrzynki przekazań nie jest przedstawiany jako zero.

### 2. Wykonanie zespołowe i MASTER

- Ujednolicić podgląd planu, właścicieli, zależności i warunków startu.
- Wzmocnić weryfikację, czy końcowa synteza MASTER uwzględnia wszystkie wymagane raporty i recenzje.
- Wyraźnie odróżniać wynik agenta, dowód hosta i wniosek MASTER.
- Kontynuować bezpieczne wznowienie tylko z potwierdzonych checkpointów i archiwum.

### 3. Pamięć i wiedza

- Wspólny kontekst projektu z pochodzeniem wpisu: użytkownik, agent, wynik narzędzia lub potwierdzony fakt.
- Reguły aktualizacji, konfliktów, wygaszania i limitów pamięci.
- Nie awansować twierdzeń agenta do faktów bez dowodów.

### 4. Dostawcy i modele

- Czytelny status profilu, dostępności, limitu i kosztu.
- Jasne przypisanie modelu do agenta i fallback tylko według jawnej polityki.
- Redakcja sekretów we wszystkich logach i raportach.

### 5. UX

- Centrum MASTER pokazuje: cel, skład zespołu, status, postęp, koszty/tokeny, przekazania i wynik.
- Diagnostyka jednym raportem do skopiowania.
- Mniej tabel, krótsze opisy i jasne komunikaty blokad.

## Kryteria gotowości 0.3

1. Unit Tests oraz Gradle Wrapper Validation przechodzą na dokładnym końcowym SHA.
2. Android Build generuje debug i podpisany release APK.
3. Raport XML jest odczytany: rzeczywista liczba testów, failures, errors, skipped.
4. Metadane APK potwierdzają `applicationId=pl.aiforteca.app`, `versionName=0.3`, `versionCode=4`.
5. Testy ręczne na urządzeniu obejmują nowy raport przebiegu, ponowne otwarcie aplikacji, restart procesu i przypadki brakujących danych.
6. Nie ma niezamkniętych błędów krytycznych w przepływie MASTER/agent/provider.

## Następny pakiet po audycie

Pakiet 2: pełny podgląd wykonania MASTER — ujednolicenie stanu zadania, wyników agentów, aktywności, przekazań i checkpointów w jednym read-modelu, bez dodawania drugiego źródła prawdy.
