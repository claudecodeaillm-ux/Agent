# 모노드피 리눅스 (Electron)

웹 본체(`www/index.html`)를 감싼 데스크톱 앱. 가상 브라우저는 메인 프로세스의
`BrowserView`로 띄우고, 에이전트가 IPC로 조종한다.

## 렌더러 연동 인터페이스

`window.monoDesktop`가 있으면 Electron 환경이다.

```js
const b = window.monoDesktop.browser;

await b.open("https://example.com");        // 열기 (프로토콜 없으면 https:// 자동)
await b.setBounds({ x, y, width, height }); // 패널 영역에 맞추기 (창 기준 CSS px)
await b.hide();                             // 숨기기 (상태 유지)
await b.close();                            // 닫기
await b.back(); await b.forward(); await b.reload();
await b.state();                            // { open, url, title, canGoBack, canGoForward, loading }

await b.click("로그인");                     // 보이는 텍스트로 클릭
await b.click("#submit-btn");               // CSS 셀렉터로 클릭
// → { ok: true, text } 또는 { ok: false, error }

await b.type({ text: "검색어", submit: true });          // 입력칸 자동 탐색 + Enter
await b.type({ selector: "#q", text: "검색어" });        // 셀렉터 지정

await b.scroll({ y: 600 });                 // 스크롤 (음수면 위로)
await b.read();                             // { url, title, text(최대 8000자), links[{text,href}] }
await b.screenshot();                       // { dataUrl } PNG

const off = b.onNavigation((state) => {});  // 주소/제목/로딩 변경 알림, off()로 해제
```

## 패널 연동 요령 (앱 쪽)

- 가상 브라우저 패널이 열릴 때 패널 본문 영역의 `getBoundingClientRect()`를
  `setBounds`로 넘기고, 창 리사이즈/패널 이동 시 다시 넘긴다.
- 패널을 닫으면 `hide()`, 완전히 종료하면 `close()`.
- 주소창은 `onNavigation`의 `url`로 동기화한다.
- 에이전트 도구(browser_open/click/type/read 등)는 위 API를 그대로 호출하면 된다.

## 빌드

워크플로가 `src-parts`를 조립해 저장소 루트 `www/index.html`을 만든 뒤:

```bash
cd electron && npm install && npx electron-builder --linux AppImage
```
