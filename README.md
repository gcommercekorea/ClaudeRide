# 김우철 · Claude Ride

말로 명령하면 Claude가 안드로이드 폰 화면을 보고 대신 눌러 주는 앱입니다.

- 앱 소스: [`김우철/ClaudeRide`](김우철/ClaudeRide) (사용법은 그 폴더의 README)
- 설치 파일(APK): 오른쪽 **Releases**의 최신 버전
- 앱 안의 **6. 업데이트**가 Releases를 확인해서 새 버전을 받아 설치합니다.

## 자동 배포
`김우철/ClaudeRide`가 바뀌어 `main`에 올라가면 GitHub Actions(`.github/workflows/release.yml`)가
앱을 빌드·서명해서 Releases에 올립니다. 서명 키는 저장소에 없고, 저장소 설정의 Actions 시크릿
(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`)에만 있습니다.

## 오류 보고
앱의 **7. 실행 기록 · 오류 보고 → 오류 보고하기**를 누르면 실행 기록이 담긴 이슈가
`auto-report` 라벨로 만들어집니다. 이 기록을 보고 고친 버전을 올리면, 앱에서 업데이트로 받습니다.
