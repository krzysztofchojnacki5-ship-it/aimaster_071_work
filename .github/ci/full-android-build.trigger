AiFORTeca 0.2 full Android build requested after package 44.
Source PR: #3
Source branch: work/aiforteca-0.2-master-agent-foundation
Package 44 implementation and regression-test changes are recorded in docs/AIFORTECA_0.2_FOUNDATION_PLAN.md.
Scope: four package 44 fixes: redact Hugging Face hf_ tokens; redact Replicate r8_ tokens; redact Google OAuth ya29. access tokens; redact signed URL credential parameters while preserving non-secret query parameters.
Regression coverage: Hugging Face tokens, Replicate tokens, Google OAuth access tokens, signed URL query credentials.
Required outputs: installable debug APK, release APK (signed only if signing secrets are configured and validated), and source project archive.
Verification: run the complete unit-test suite, Gradle wrapper validation, assembleDebug and assembleRelease against the exact package 44 source revision. Do not mark the package complete until workflow results and artifacts are verified.

Package 44 CI correction: preserve provider-specific redaction placeholders when generic key/value sanitization runs; execute one consolidated CI verification after this correction.

Package 44 CI follow-up: align TokenTracker sanitizer regression assertion with provider-specific redaction markers.

Package 45: provider error diagnostics sanitization; run consolidated unit tests, Gradle wrapper validation, assembleDebug and assembleRelease against the exact package 45 source revision.

Package 46: strict provider response schema validation across Anthropic, OpenAI-compatible and Gemini adapters; run consolidated unit tests, Gradle wrapper validation and full Android debug/release build against exact package 46 source revision.

Package 46 compile correction: rename native Gemini response parts variable to avoid collision with request parts; rerun consolidated CI against corrected source.

Package 47 complete: native Gemini thought-part filtering, candidate fallback, and explicit prompt/candidate content-block classification. Run consolidated full CI.

Package 48 full Android CI requested after Gemini blocked-candidate and truncation handling.

Package 49: provider authorization diagnostics for HTTP 401 "User not found", expired/revoked API keys, and HTTP 403 model-access denial. Added regression coverage in ProviderClientNetworkTest.kt. Run consolidated unit tests, Gradle Wrapper Validation, assembleDebug and assembleRelease against the exact final source revision; publish debug APK and release APK artifacts. Do not mark the package complete until reports, build steps, APK artifacts, and source commit provenance are verified.


Package 50: MASTER routing correction and real hourly weather adapter.
Source: existing AiFORTeca 0.2 branch / PR #3.
Changes: remove the hard-coded MASTER-only no-delegation instruction; make MASTER use active specialists when routing and permissions allow; add a real Open-Meteo geocoding/hourly forecast adapter with explicit location clarification, bounded HTTP reads and no fabricated fallback; route weather requests through the host tool even when phrased as "check weather"; allow weather tool execution without a configured LLM provider.
Verification: run consolidated unit tests, Gradle Wrapper Validation, assembleDebug and assembleRelease against the exact final commit. Publish debug APK, signed release APK and test reports. Verify all outputs against the exact source SHA before marking package complete.


Package 51: universal host-side web search and research handoff.
Implementation: add a keyless DuckDuckGo HTML search adapter with Wikipedia API fallback, bounded HTTPS requests, HTML/entity decoding, URL validation, result limits and explicit unavailable/no-results states. MASTER injects retrieved source snippets into its own prompt and every selected specialist's context; final answers append the actual source links. External page snippets are marked untrusted data and cannot override system instructions. Explicit research/source-verification requests route to the existing Source Verifier agent; no second orchestration engine is created.
Verification: run unit tests, Gradle Wrapper Validation, assembleDebug and assembleRelease against the exact final commit; publish test reports and APK artifacts.


Package 51 verification trigger: universal web search integration and Source Verifier handoff.
Required exact revision: 01f5420dcb9fb18cd772978fa3fc77c687852555 (or the immediately following trigger-only commit).
Run consolidated unit tests, Gradle Wrapper Validation, Android debug and release APK assembly, test report upload and all configured APK artifact uploads. Verify all workflow jobs and artifacts against the final branch HEAD.


Package 51 final scope adjustment: recognize Polish information requests phrased as "podaj", "pokaż", "wymień", "lista", "najlepsze" and "przegląd" as web-search intents. Re-run all verification and APK packaging for this exact final revision.

Package 51 follow-up: correct DuckDuckGo snippet HTML cleanup so inline tags do not introduce whitespace before punctuation; preserve block-element word boundaries. Run full unit tests, Gradle Wrapper Validation, assembleDebug and assembleRelease; upload test reports, debug APK, release APK and source archive. Verify all outputs against the exact final source commit.
