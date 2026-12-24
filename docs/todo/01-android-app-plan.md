# 안드로이드 앱 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 폰에서 PC·프로젝트·워크트리·세션을 골라 claude/jcode에 명령을 보내고 결과를 보는 앱을 `app/`에 만든다.

**Architecture:** 단일 Activity + Compose. 화면 상태는 `BatonViewModel` 하나가 들고, worker 호출은 `WorkerApi`, 저장은 `Store`가 맡는다. 판단 로직(주소 검사, 대화 병합 등)은 Android에 의존하지 않는 순수 함수로 두고 JVM 테스트로 확인한다.

**Tech Stack:** Kotlin 2.1.10, AGP 8.9.3, Gradle 8.11.1, Compose BOM 2025.01.00 (모두 `tunnel-scout`와 같은 버전). HTTP는 `HttpURLConnection`, JSON은 `org.json`.

**Spec:** `docs/02-specs.md` (앱 화면, 실행 결과 보관, 접속). worker API의 기준은 `worker/worker.py`.

## Global Constraints

- 패키지·applicationId `io.github.mhe1239.baton`, 앱 이름 `baton`, minSdk 26, compileSdk·targetSdk 36
- Gradle 루트는 `app/`이고 모듈은 `app/app/`이다. 아래 경로에서 `SRC` = `app/app/src/main/java/io/github/mhe1239/baton`, `TEST` = `app/app/src/test/java/io/github/mhe1239/baton`
- 빌드 JDK는 `~/.jdks/jbr-21.0.11`. 기본 JDK 25로는 Gradle 8.11이 실행되지 않는다
- 추가 의존성: activity-compose, lifecycle-viewmodel-compose, material3, coroutines-android. 테스트는 junit 4.13.2, `org.json:json`. 그 외는 넣지 않는다
- 화면 문구는 한국어. 토큰은 로그와 오류 문구에 넣지 않는다
- `session_id`는 항상 `"new"` 또는 실제 ID를 보낸다. 생략하면 worker가 최근 세션에 이어 붙인다
- 커밋에 AI 공동 작성자 표시를 넣지 않는다. 푸시는 매번 묻는다

빌드·테스트 명령 (이하 `GRADLE`):

```bash
cd app && JAVA_HOME="$HOME/.jdks/jbr-21.0.11" ./gradlew testDebugUnitTest assembleDebug
```

## Review Focus

1. `POST /jobs` 응답을 받기 전에 연결이 끊김 → 자동으로 다시 보내지 않고 "전송됐는지 알 수 없음"을 표시한다 (Task 2, 4)
2. 실행 중에 앱을 닫았다 다시 엶 → 질문이 두 번 보이지 않고 결과가 이어서 온다 (Task 3, 4)
3. worker가 재시작돼 job이 404 → 무한 조회하지 않고 지난 대화를 다시 불러온다 (Task 4)
4. 응답을 기다리는 동안 다른 세션으로 이동 → 결과가 엉뚱한 채팅에 붙지 않는다 (Task 4)
5. 화면 회전 → VPN 전환 신호를 다시 보내지 않는다 (Task 6)

---

### Task 1: Tailscale 자동 연결 실기 확인 (코드 없음)

접속 1안의 성립 여부를 먼저 정한다. 폰을 USB로 연결하고, Tailscale을 끈 상태에서 시작한다.

- [ ] **Step 1: broadcast 확인**

  ```bash
  adb shell am broadcast -a com.tailscale.ipn.CONNECT_VPN -n com.tailscale.ipn/.IPNReceiver
  ```

  통과 기준: 10초 안에 PC의 `tailscale status`에서 폰이 online. Tailscale 강제 종료 상태에서도 `--include-stopped-packages`를 붙여 한 번 더 확인한다.
- [ ] **Step 2: Step 1이 실패하면 Activity 확인**

  ```bash
  adb shell am start -a com.tailscale.ipn.CONNECT_VPN -n com.tailscale.ipn/.AutomationActivity
  ```

  Tailscale 공개 소스 main에 있는 화면 없는 Activity다. 설치된 버전에는 없을 수 있다.
- [ ] **Step 3: 다른 VPN(Proton)을 켠 상태에서 성공한 방법을 반복한다**
- [ ] **Step 4: 성공한 방법을 `docs/02-specs.md` 접속 절에 적고 커밋한다.** 둘 다 실패하면 Task 6의 자동 연결을 빼고 2안(Funnel)을 쓸지 사용자에게 묻는다. Task 2~5는 결과와 무관하게 진행한다.

### Task 2: 프로젝트 뼈대와 worker 통신

**Files:**
- Create: `app/` Gradle 파일(`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, wrapper), `app/app/build.gradle.kts`, `AndroidManifest.xml`, `SRC/MainActivity.kt`(빈 화면)
- Create: `SRC/Models.kt`, `SRC/WorkerApi.kt`
- Modify: `.gitignore` (`app/.gradle/`, `app/local.properties`, `app/**/build/`)
- Test: `TEST/WorkerApiTest.kt`

**Interfaces — Produces:**

```kotlin
enum class Agent { claude, jcode }
data class Pc(val name: String, val url: String, val token: String)
data class Worktree(val path: String, val branch: String)
data class Session(val id: String, val mtime: String, val title: String, val preview: String)
data class Turn(val user: String, val assistant: String)
data class RunResult(val ok: Boolean, val output: String, val sessionId: String?)
sealed interface Submit {
    data class Started(val jobId: String) : Submit
    data class Rejected(val message: String, val busy: Boolean) : Submit
}
sealed interface JobState {
    data object Running : JobState
    data object Lost : JobState               // 404
    data class Done(val result: RunResult) : JobState
}
class AuthException : IOException()           // 403
class UnknownDelivery(cause: IOException) : IOException(cause)

fun normalizeUrl(input: String): String?      // null = 허용하지 않는 주소
fun baseName(path: String): String

class WorkerApi(pc: Pc) {                     // 모두 Dispatchers.IO에서 실행
    suspend fun projects(): Pair<List<String>, Agent>
    suspend fun worktrees(cwd: String): List<Worktree>
    suspend fun sessions(cwd: String, agent: Agent): List<Session>   // limit=3
    suspend fun history(cwd: String, sessionId: String, agent: Agent): List<Turn>
    suspend fun submit(prompt: String, cwd: String, sessionId: String, agent: Agent): Submit
    suspend fun job(id: String): JobState
}
```

- [ ] **Step 1: 실패하는 테스트 작성.** 서버는 JDK의 `com.sun.net.httpserver.HttpServer`를 임의 포트로 띄운다.

```kotlin
// normalizeUrl: http는 Tailscale 주소(100.64.0.0/10, *.ts.net)만, 그 외는 https만
assertEquals("http://100.116.48.123:8090", normalizeUrl(" 100.116.48.123 "))
assertEquals("http://pc.tail1.ts.net:8090", normalizeUrl("http://pc.tail1.ts.net:8090/"))
assertEquals("https://pc.tail1.ts.net", normalizeUrl("https://pc.tail1.ts.net"))
assertNull(normalizeUrl("http://192.168.0.5:8090"))
assertNull(normalizeUrl("http://100.128.0.1:8090"))
assertNull(normalizeUrl("http://100.64.0.1.evil.com"))
// baseName: worktree 경로는 git이 '/'로 준다
assertEquals("baton", baseName("C:\\Creator\\baton"))
assertEquals("wt1", baseName("C:/Creator/wt1"))
```

  통신 테스트의 이름과 단언:
  - `submitSendsTokenAndNewSession`: 헤더 `x-token`이 토큰과 같고, 본문이 `{"prompt","cwd","session_id":"new","agent":"jcode"}`, 결과는 `Started("j1")`
  - `submitBusy`: `{"ok":false,"busy":true,"output":"이 세션은 이미 실행 중입니다"}` → `Rejected("이 세션은 이미 실행 중입니다", true)`
  - `submitDroppedResponseIsNotRetried`: 서버가 요청을 읽고 응답 없이 끊으면 `UnknownDelivery`, 서버가 받은 요청 수는 1
  - `submitConnectionRefusedIsPlainIOException`: 닫힌 포트면 `UnknownDelivery`가 아닌 `IOException`
  - `jobStates`: running / done / 404 → `Running` / `Done` / `Lost`
  - `doneWithNullSession`: `"session_id":null` → `sessionId == null` (문자열 `"null"`이 아님)
  - `forbidden`: 403 → `AuthException`
- [ ] **Step 2: `GRADLE` 실행 → 컴파일 실패 확인**
- [ ] **Step 3: 구현.** 연결 5초, 읽기 30초 제한. POST는 `setFixedLengthStreamingMode`를 써서 `HttpURLConnection`이 끊긴 요청을 스스로 다시 보내지 못하게 한다. `connect()` 성공 뒤의 `IOException`만 `UnknownDelivery`로 감싼다. 매니페스트는 `INTERNET`, `allowBackup=false`, `usesCleartextTraffic=true`(IP 대역은 network security config로 지정할 수 없어 `normalizeUrl`이 막는다)
- [ ] **Step 4: `GRADLE` 통과 확인**
- [ ] **Step 5: 커밋** `feat: add android app skeleton and worker client`

### Task 3: 저장과 대화 병합

**Files:** Create `SRC/Store.kt`, `SRC/Chat.kt` / Test `TEST/ChatTest.kt`, `TEST/StoreTest.kt`

**Interfaces — Produces:**

```kotlin
data class Target(val pc: String, val project: String, val cwd: String, val agent: Agent,
                  val sessionId: String, val title: String)   // 새 세션은 sessionId "new"
data class Pending(val jobId: String, val target: Target, val prompt: String)
data class SavedState(val pcs: List<Pc>, val agents: Map<String, Agent>, val last: Target?,
                      val pending: List<Pending>, val returnPackage: String, val returnAction: String)
fun agentKey(pc: String, project: String): String
fun SavedState.toJson(): String               // 토큰 제외
fun savedStateFrom(json: String, tokens: Map<String, String>): SavedState
class Store(context: Context) { fun load(): SavedState; fun save(s: SavedState) }
fun withPending(history: List<Turn>, pending: Pending?): List<Turn>
```

- [ ] **Step 1: 실패하는 테스트 작성**

```kotlin
val h = listOf(Turn("q1", "a1"), Turn("q2", ""))
assertEquals(h, withPending(h, pending("q2")))                        // 이미 기록됨: 중복 없음
assertEquals(h + Turn("q3", ""), withPending(h, pending("q3")))       // 아직 기록 전
val mid = listOf(Turn("q", "확인해 보겠습니다"))                          // 실행 중에는 중간 문장이 답으로 온다
assertEquals(mid, withPending(mid, pending("q")))
val long = "x".repeat(5000)                                           // worker는 4,000자로 자름
assertEquals(1, withPending(listOf(Turn(long.take(4000), "")), pending(long)).size)
```

  - `stateRoundTrip`: 모든 필드가 `toJson` → `savedStateFrom` 뒤에 같다
  - `jsonHasNoToken`: `toJson()` 결과에 토큰 문자열이 없다
  - `brokenJsonGivesEmptyState`: `"{"` → 빈 `SavedState`
- [ ] **Step 2: 실패 확인 → 구현.** `Store`는 `SharedPreferences`를 쓰고, 토큰은 Android Keystore의 AES-GCM 키로 암호화한다 (`security-crypto`는 지원 종료). 복호화에 실패하면 토큰을 빈 값으로 두어 다시 입력받는다
- [ ] **Step 3: `GRADLE` 통과 확인, 커밋** `feat: add app storage and chat merge`

### Task 4: ViewModel (선택 흐름과 job 조회)

**Files:** Create `SRC/BatonViewModel.kt` / Test `TEST/BatonViewModelTest.kt`

**Interfaces**
- Consumes: Task 2, 3의 타입. 테스트에서 바꿀 수 있게 `WorkerApi`의 메서드를 `interface Worker`로 빼고 `WorkerApi : Worker`로 한다. 저장도 `load`/`save` 함수로 주입한다
- Produces:

```kotlin
enum class Screen { Settings, Projects, Worktrees, Sessions, Chat }
data class UiState(val screen: Screen, val saved: SavedState, val pc: Pc?, val projects: List<String>,
                   val worktrees: List<Worktree>, val sessions: List<Session>, val target: Target?,
                   val turns: List<Turn>, val running: Boolean, val loading: Boolean, val message: String?)
class BatonViewModel(load: () -> SavedState, save: (SavedState) -> Unit, worker: (Pc) -> Worker,
                     scope: CoroutineScope, pollMs: Long = 3000) {
    val state: StateFlow<UiState>
    fun selectPc(pc: Pc); fun selectProject(path: String); fun selectWorktree(w: Worktree)
    fun setAgent(a: Agent); fun openSession(s: Session?)      // null = 새 세션
    fun send(prompt: String); fun back(); fun refresh()
    fun savePcs(pcs: List<Pc>); fun saveReturnVpn(pkg: String, action: String)
    fun onForeground(); fun onBackground()                    // 조회 시작·중지
}
```

- [ ] **Step 1: 실패하는 테스트 작성** (가짜 `Worker`, `pollMs = 1`)
  - `oneWorktreeSkipsWorktreeScreen`: 워크트리 1개 이하 → `Sessions`, 2개 → `Worktrees`
  - `agentDefaultsToWorkerThenSaved`: 저장된 값이 없으면 `/projects`의 agent, `setAgent` 뒤에는 저장값
  - `newSessionBecomesReturnedId`: 새 세션 전송이 끝나면 `target.sessionId`가 결과의 ID, 다음 전송도 그 ID
  - `failedResultKeepsSessionId`: 결과의 `sessionId`가 null이면 기존 ID 유지
  - `sendWhileRunningIgnored`: 같은 채팅에서 실행 중이면 `submit` 호출은 1회
  - `resumePendingAfterRestart`: 저장된 `Pending`이 있는 상태로 시작하고 채팅을 열면 조회를 이어가고, 끝나면 `pending`에서 제거
  - `lostJobReloadsHistory`: `Lost` → `history` 재조회, `running == false`, pending 제거, 안내 문구 표시
  - `resultGoesToItsOwnChat`: A에서 전송하고 B로 이동 → A의 결과가 B의 `turns`에 없다
  - `unknownDeliveryDoesNotResend`: `submit` 호출 1회, 문구는 "전송됐는지 알 수 없습니다. 새로고침해 확인하세요"
  - `pollNetworkErrorKeepsPending`: 조회 중 `IOException` → pending 유지, 다음 주기에 다시 조회
  - `backgroundStopsPolling`: `onBackground()` 뒤에는 `job` 호출이 늘지 않는다
- [ ] **Step 2: 실패 확인 → 구현.** 시작 화면은 PC가 없으면 `Settings`, `last`가 있으면 그 채팅, 아니면 `Projects`. 목록 조회의 연결 실패는 VPN이 붙는 시간을 고려해 15초까지 2초 간격으로 재시도한다 (`submit`은 재시도하지 않는다). `Rejected`이면 입력한 문장을 지우지 않는다
- [ ] **Step 3: `GRADLE` 통과 확인, 커밋** `feat: add selection flow and job polling`

### Task 5: 화면

**Files:** Create `SRC/Screens.kt` / Modify `SRC/MainActivity.kt`

- [ ] **Step 1: 화면 구현**
  - 상단: `note / knu-academic-chatbot / jcode / 학사일정 크롤러` 형식의 현재 대상, 뒤로 가기, 설정
  - Projects: PC 탭 + 최근순 목록. Worktrees: 폴더 이름과 브랜치(없으면 `detached`)
  - Sessions: claude/jcode 전환, `+ 새 세션`, 세션 3개(제목, 시간, 미리보기)
  - Chat: 지난 대화 + 새 대화. 600자를 넘는 답은 앞 600자와 [더보기]. 실행 중 표시. 여러 줄 입력창과 전송 버튼(엔터는 줄바꿈). 답은 길게 눌러 복사할 수 있다
  - Settings: PC 추가·수정·삭제(이름, 주소, 토큰은 가림), 복귀 VPN의 패키지와 action. `normalizeUrl`이 null이면 저장을 막고 이유를 표시한다
  - 시스템 뒤로 가기 = `back()`. 키보드와 시스템 막대가 입력창을 가리지 않는다 (`imePadding`, targetSdk 36은 edge-to-edge 강제)
- [ ] **Step 2: `GRADLE` 통과 확인.** 에뮬레이터에 설치해 각 화면과 키보드가 올라온 채팅 화면을 캡처해 본다
- [ ] **Step 3: 커밋** `feat: add app screens`

### Task 6: VPN 전환

**Files:** Create `SRC/VpnSwitch.kt` / Modify `SRC/MainActivity.kt`, `AndroidManifest.xml` (`<queries><package android:name="com.tailscale.ipn"/></queries>`) / Test `TEST/VpnSwitchTest.kt`

**Interfaces — Produces:**

```kotlin
class ForegroundGate { fun onStart(): Boolean; fun onStop(changingConfigurations: Boolean): Boolean }
fun connectTailscale(context: Context)        // Task 1에서 성공한 방법
fun returnVpn(context: Context, pkg: String, action: String)   // 둘 중 하나라도 비면 아무것도 안 함
```

- [ ] **Step 1: 실패하는 테스트 작성**

```kotlin
val g = ForegroundGate()
assertTrue(g.onStart()); assertFalse(g.onStop(true)); assertFalse(g.onStart())   // 회전
assertTrue(g.onStop(false)); assertTrue(g.onStart())                             // 실제로 나갔다 옴
```

- [ ] **Step 2: 실패 확인 → 구현.** gate는 회전에도 남도록 프로세스 단위로 둔다. broadcast에는 `FLAG_INCLUDE_STOPPED_PACKAGES`를 붙인다. Task 1에서 Activity 방식이 선택되면 그 Activity가 `onStop`→`onStart`를 일으켜 반복 실행되지 않는지 실기에서 확인한다
- [ ] **Step 3: `GRADLE` 통과 확인, 커밋** `feat: switch vpn on app foreground`

`tunnel-scout`를 복귀 VPN으로 쓰려면 그 앱을 고쳐야 한다. 지금은 연결 진입점이 모두 `exported="false"`라 다른 앱이 켤 수 없다. 이 계획에는 넣지 않는다.

### Task 7: note PC와 폰으로 전체 확인

- [ ] **Step 1: note에서 worker 실행.** `worker/.env.bot`에 256비트 무작위 `SECRET_TOKEN`과 `AGENT`를 둔다 (파일은 사용자가 만든다). Tailscale 주소에만 연다: `uvicorn worker:app --host 100.116.48.123 --port 8090`
- [ ] **Step 2: 폰(Android 16 / One UI 8.5)에 설치하고 확인**
  - 새 세션과 이어가기: claude, jcode 각각
  - 실행 중 앱 닫기 → 다시 열기 → 결과 수신
  - 실행 중 worker 재시작 → 멈추지 않고 지난 대화 표시
  - 두 프로젝트 동시 실행, 한글 여러 줄 입력, 회전
  - 틀린 토큰 → 인증 오류 문구
- [ ] **Step 3: 문서 정리.** `docs/01-folder-architecture.md`에 `app/`을 추가하고, `docs/reports/`에 보고서를 쓰고, 이 파일과 `00-todo-list.md`의 줄을 지운다. 커밋 `docs: close android app plan`
