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
