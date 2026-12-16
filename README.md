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
