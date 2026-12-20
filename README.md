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
