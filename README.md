# 드피 에이전트 (Depiy Agent)

Liquid Glass 실제 컴포넌트(MIT) 기반 범용 채팅 AI 에이전트. 드피 허브 주황 `#F8935F` 그라데이션 디자인.

## 기능
- 제공자 선택: OpenRouter(기본, 무료 모델 동적 로딩) · Groq · Cerebras · Google AI Studio · 사용자 지정
- API 키는 사용자가 앱 설정에 직접 입력, 기기 localStorage에만 저장
- 스트리밍 채팅, 도구 호출(계산기·시간·할 일·메모·날씨·가상 브라우저)
- 가상 브라우저 패널 + 피클 커서 클릭 연출
- 답변/도구 완료 시 알림창 표시

## APK 빌드
`main`에 푸시하면 GitHub Actions가 Capacitor로 디버그 APK를 빌드해
Releases의 `apk-latest`에 `depiy-agent.apk`로 게시합니다.

## 라이선스
Liquid Glass 컴포넌트는 MIT 라이선스 (https://github.com/bilalgursen/liquid-glass).

## 네이티브 화면 조작 (접근성 + 피클 클릭)

`native/` 폴더는 워크플로가 `android/app/src/main/`에 복사하고
`scripts/patch_android.py`가 매니페스트·gradle을 패치합니다.

- `MonoAccessibilityService`: 화면 노드 트리 읽기, 좌표/텍스트 클릭, 스크롤, 뒤로가기.
  사용자가 설정 > 접근성 > 모노드피 화면 조작을 직접 켜야 동작합니다.
- `MonoPlugin`: JS에서 `window.Capacitor.Plugins.Mono`로 호출.

```js
const Mono = window.Capacitor.Plugins.Mono;
await Mono.isAccessibilityEnabled();        // { enabled }
await Mono.openAccessibilitySettings();     // 접근성 설정 열기
const { text, nodes } = await Mono.getScreenText();
await Mono.showPickle({ x: 540, y: 1200 }); // 피클 커서 오버레이 연출
await Mono.clickAt({ x: 540, y: 1200 });
await Mono.clickText({ text: "확인" });      // { ok, x, y }
await Mono.scroll({ direction: "down" });   // up/down/left/right
await Mono.goBack();
```

### 현재 위치 (날씨·지역 컨텍스트)

`MonoPlugin`이 `ACCESS_COARSE_LOCATION`·`ACCESS_FINE_LOCATION` 권한을 선언하고
Capacitor 런타임 권한(`alias: "location"`)으로 첫 요청 때 한 번 허용 팝업을 띄웁니다.

```js
const Mono = window.Capacitor.Plugins.MonoPlugin;
await Mono.hasLocationPermission();            // { granted } — 팝업 없이 확인
await Mono.getLocation({});                     // 권한 없으면 1회 허용 팝업 → { ok, lat, lon, region }
await Mono.getLocation({ silent: true });       // 앱 시작 시 조용한 갱신(팝업 없음)
```

웹의 `window.MonoWeather`가 이 결과를 받아 `wxFetch`(Open-Meteo)로 현재 위치 날씨를 조회하고,
`contextText()`로 "사용자 현재 위치: 대전 서구 괴정동 (위도 …, 경도 …)" 같은 컨텍스트를
AI 시스템 프롬프트에 자동 주입합니다. 위치 권한을 거부하면 서울 기준으로 안내하며 폴백합니다.

## 인앱 네이티브 WebView 브라우저 (`MonoBrowser`)

X-Frame-Options / CSP `frame-ancestors` 때문에 iframe 임베드가 막히는 사이트(m.soundcloud.com 등)를
위해 앱의 인앱 브라우저는 `<iframe>` 대신 네이티브 Android `WebView`(`MonoBrowserPlugin`)를 씁니다.

```js
const B = window.Capacitor.Plugins.MonoBrowser;
await B.openBrowser({ url, x, y, width, height, dpr });   // WebView 배치·열기(같은 URL 이면 재로드 안 함)
await B.navigateBrowser({ url, x, y, width, height, dpr });
await B.goBack(); await B.goForward(); await B.reload();
await B.hideBrowser();      // 모달·채팅 탭에 가리지 않게 숨김
await B.closeBrowser();     // 숨기고 제거
await B.setBrowserBounds({ x, y, width, height, dpr });
B.addListener("browserState", s => { /* url, title, canGoBack, canGoForward, loading, visible */ });
```

웹(`window.MonoBrowser`)은 웹 상단 바(`<` `>` `↻` `주소` `↗` `✕`) 아래 `#mono-browser-viewport`
영역을 재서 네이티브 WebView 를 배치하고, 하단 플로팅 버튼(`화면 조작`·`초대`)을 가리지 않도록
아래 끝을 그 위로 올립니다. 페이지 이동 시 URL·제목·뒤로/앞으로 가능 여부가 상단 바에 실시간으로
동기화됩니다. 네이티브 플러그인이 없는 웹 브라우저에서는 기존 iframe 폴백을 그대로 씁니다.

`WebView` 설정: JavaScript·DOM Storage·서드파티 쿠키 허용, WebView 표식을 뺀 모바일 Chrome UA,
`mediaPlaybackRequiresUserGesture=false`, `intent://`·외부 스킴은 외부 앱으로 안전하게 넘김.

피클 오버레이는 "다른 앱 위에 표시" 권한이 필요합니다. 없으면
`showPickle`이 권한 설정 화면을 열고 `{ ok: false, overlay: false }`를 반환합니다.

## ⚡ 초고속 화면 조작 모드 (2026-12-20)

- **연속 배치 액션**: AI가 `{"actions":[{...},{...},...]}` 로 최대 5개 동작(누르기 → 입력 → 엔터 등)을 한 번에 돌려주면 100~180ms 간격으로 이어서 실행합니다. `launch_app` 직후에는 창 전환을 최대 600ms 확인하고, 중간 동작이 실패하면 남은 배치를 멈추고 화면을 다시 읽어 재판단합니다.
- **텍스트 우선 고속 모드(기본 ON, 설정 → 에이전트 탭에서 토글)**: 매 단계 스크린샷 대신 접근성 노드(텍스트·설명·누를 수 있음·입력 가능·중심 좌표·패키지명)만 보내고 스텝 간 300ms(`launch_app` 뒤 700ms)로 이어갑니다. 접근성 노드가 3개 미만이거나 직전 동작이 실패했거나 AI가 `{"action":"need_screenshot"}` 를 요청할 때만 `captureScreenshot()` 으로 스크린샷을 찍어 비전 모델에 다시 묻습니다. (설정 키 `localStorage.mono_fast_mode`, `0`이면 기존 매 단계 스크린샷 방식)
- **0초 딥링크/로컬 즉발**: “유튜브에서 OO 검색해줘/틀어줘”, “쿠팡에서 OO 검색해줘”, “네이버/구글에서 OO 검색해줘”, “유튜브 열어줘” 는 모델 호출 없이 `MonoPlugin.openUrl`(Intent.ACTION_VIEW)로 바로 열고, 인앱 브라우저가 열려 있으면 `MonoBrowser.navigate` 로 바로 이동합니다.
- **WebView DOM 직접 제어**: `MonoBrowserPlugin.evalJs({code})` / `window.MonoBrowser.evalJs(code)` 추가. 인앱 브라우저가 활성 상태면 `click_text`·`input_text`·`key` 가 페이지 DOM을 먼저 조작하고, AI는 `{"action":"eval_js","code":"..."}` 도 쓸 수 있습니다.

## 초대장 시스템 (Supabase)

`supabase/invites.sql`을 Supabase SQL Editor에서 한 번 실행하세요.
테이블 직접 수정은 RLS로 막혀 있고, 코드 생성/사용은 RPC로만 됩니다.

```js
// 초대 코드 만들기 (로그인 필요)
const { data } = await supabase.rpc("create_invite", {
  p_max_uses: 1,      // 기본 1
  p_expires_days: 7,  // 기본 7일
});
// data: { ok: true, code: "ABCD2345", max_uses, expires_at }

// 초대 코드 사용하기 (가입/로그인 후)
const { data: result } = await supabase.rpc("redeem_invite", {
  p_code: "ABCD2345",
});
// result: { ok: true, invite_id, remaining }
// 실패 시 { ok: false, reason: "invalid_code" | "expired" | "exhausted"
//                              | "already_redeemed" | "own_invite" | "not_authenticated" }

// 내가 만든 초대장 목록
const { data: myInvites } = await supabase
  .from("invites")
  .select("code, uses, max_uses, expires_at, created_at")
  .order("created_at", { ascending: false });
```
