# 모노드피 전용 리눅스 서버

모노드피가 자기 리눅스 컴퓨터를 갖는 구조예요. 앱에서 말하면 이 서버의
Chromium 브라우저를 조종해서 페이지를 열고, 클릭하고, 입력하고, 읽어옵니다.
Muse가 클라우드 컴퓨터를 쓰는 것과 같은 방식이에요.

Oracle Cloud 무료 VM(Always Free)에 올리는 기준으로 설명합니다.

## 1. Oracle Cloud 무료 VM 만들기

1. https://www.oracle.com/cloud/free/ 에서 가입해요.
   - 카드 인증이 필요하지만 Always Free 범위에서는 요금이 나가지 않아요.
   - 홈 리전은 나중에 바꿀 수 없으니 한국과 가까운 곳(예: Seoul, Tokyo)을 골라요.
2. 콘솔에서 **Compute → Instances → Create instance**
   - 이름: `mono-depiy`
   - 이미지: **Ubuntu 24.04** (또는 22.04)
   - Shape: **VM.Standard.A1.Flex** (Ampere ARM, Always Free)
     - OCPU 4개 / 메모리 24GB까지 무료예요. 처음이면 2 OCPU / 12GB도 충분해요.
     - "Out of capacity"가 뜨면 시간대를 바꿔 다시 시도하거나 리전 내 다른 가용 도메인을 골라요.
   - SSH 키: **Generate a key pair for me**로 만들고 개인 키를 꼭 다운로드해요.
     (이미 쓰는 공개 키가 있으면 붙여넣어도 돼요.)
3. 인스턴스가 **Running**이 되면 **Public IP address**를 메모해요.

## 2. 포트 열기 (8787)

Oracle은 두 군데를 열어야 해요.

### 2-1. 클라우드 방화벽 (Security List)

1. 인스턴스 상세 → **Subnet** 링크 → **Security Lists** → 기본 목록 클릭
2. **Add Ingress Rules**
   - Source CIDR: `0.0.0.0/0`
   - IP Protocol: TCP
   - Destination Port Range: `8787`
3. 저장

### 2-2. 서버 내부 방화벽

Oracle Ubuntu 이미지는 iptables가 기본으로 막고 있는 경우가 많아요.
SSH 접속 후 아래를 실행해요.

```bash
sudo iptables -I INPUT -p tcp --dport 8787 -j ACCEPT
sudo netfilter-persistent save   # 없으면: sudo apt install -y iptables-persistent 후 다시 실행
```

## 3. 서버 설치

SSH로 접속해요. (키 파일 권한: `chmod 400 키파일.key`)

```bash
ssh -i 키파일.key ubuntu@서버공인IP
```

그다음 설치해요.

```bash
git clone https://github.com/claudecodeaillm-ux/Agent.git
cd Agent/server
sudo bash setup.sh
```

`setup.sh`가 한 번에 해주는 것:

- Node.js 20 설치
- Playwright + Chromium 설치
- 랜덤 토큰 생성 (`/etc/mono-depiy.env`에 저장)
- systemd 서비스 `mono-depiy` 등록 (재부팅해도 자동 실행)
- 마지막에 **서버 주소와 토큰**을 출력

토큰을 직접 정하고 싶으면 `sudo MONO_TOKEN=원하는토큰 bash setup.sh`로 실행해요.
다시 실행하면 기존 토큰을 유지해요.

## 4. 앱 연결

모노드피 앱 설정에서 서버 연결에 아래를 넣어요.

- 서버 주소: `http://서버공인IP:8787`
- 토큰: 설치 마지막에 출력된 토큰

연결되면 모노드피가 이 서버의 브라우저를 조종할 수 있어요.

> 보안 참고: http라서 토큰이 암호화 없이 오가요. 개인용으로는 토큰만으로
> 충분하지만, 더 안전하게 하려면 도메인을 연결하고 Caddy 같은 리버스
> 프록시로 https를 붙이는 걸 추천해요. 토큰은 비밀번호와 같으니
> 다른 사람에게 공유하지 마세요.

## API

모든 요청(health 제외)에 `Authorization: Bearer <토큰>` 헤더가 필요해요.

| 메서드 | 경로 | 설명 |
| --- | --- | --- |
| GET | `/health` | 서버 상태 (인증 없음) |
| POST | `/browser/open` | `{url}` 페이지 열기 |
| POST | `/browser/click` | `{text}` 또는 `{selector}` 또는 `{x, y}` 클릭 |
| POST | `/browser/type` | `{value, selector?, placeholder?, label?, submit?}` 입력 |
| POST | `/browser/scroll` | `{dy}` / `{to:"top"\|"bottom"}` / `{text}` 스크롤 |
| POST | `/browser/read` | 페이지 제목·본문·링크·입력칸 읽기 |
| POST | `/browser/back` | 뒤로 가기 |
| POST | `/browser/forward` | 앞으로 가기 |
| POST | `/browser/reload` | 새로고침 |
| GET | `/browser/screenshot` | PNG 스크린샷 (`?format=json`이면 base64, `?full=1`이면 전체 페이지) |

예시:

```bash
TOKEN=설치때받은토큰
curl -X POST http://서버공인IP:8787/browser/open \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com"}'
curl -X POST http://서버공인IP:8787/browser/read \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{}'
```

localhost/사설 IP 접속은 기본 차단돼 있어요(클라우드 메타데이터 보호).
집 서버 등에서 꼭 필요하면 환경변수 `ALLOW_PRIVATE=1`을 추가해요.

## 운영

```bash
sudo systemctl status mono-depiy     # 상태
sudo journalctl -u mono-depiy -f     # 로그
sudo systemctl restart mono-depiy    # 재시작
```

업데이트는 저장소를 다시 받아 `sudo bash setup.sh`를 다시 실행하면 돼요.

## 자주 막히는 곳

- **Out of capacity**: Ampere 무료 자원이 부족한 거예요. 새벽 시간대나
  다른 가용 도메인으로 다시 시도해요.
- **앱에서 연결 안 됨**: 2번 포트 열기 두 군데를 다 했는지 확인해요.
  서버 안에서 `curl http://127.0.0.1:8787/health`가 되면 서버는 정상이에요.
- **무료 VM 회수**: Always Free ARM 인스턴스는 오래 놀면 회수될 수 있어요.
  가끔 접속해 주거나, 유료 전환(Pay As You Go) 후에도 무료 범위 내에서는
  요금이 나가지 않아요.
