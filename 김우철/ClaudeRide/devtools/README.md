# devtools/Sim.java — API 동작 시험기

폰 없이 PC에서, 앱의 실제 `ClaudeClient`와 `Agent`의 시스템 프롬프트·도구로 Claude API와 여러 단계 대화를 돌려 봅니다.
가짜 카카오톡 화면(친구 목록 → 채팅방 → 전송)을 흉내 내서, 단계가 넘어가도 API 오류가 없는지 확인합니다.

```bash
cd 김우철/ClaudeRide
./gradlew compileDebugJavaWithJavac
CP=app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes
SDK=$ANDROID_HOME/platforms/android-35/android.jar
curl -sLo /tmp/json.jar https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
mkdir -p /tmp/sim && javac -d /tmp/sim -cp /tmp/json.jar:$CP:$SDK devtools/Sim.java
CR_TEST_KEY=sk-ant-... java -cp /tmp/sim:/tmp/json.jar:$CP:$SDK kr.clauderide.app.Sim claude-haiku-5-5 "카카오톡 켜고 김철수 채팅방에 ㅎㅎ 입력하고 보내" 3
```
환경 변수 `CR_TOOLS=legacy`면 앱 자체 도구로, 아니면 컴퓨터 사용 도구로 시험합니다. 세 번째 인자는 화면 기록을 몇 개 쌓은 뒤 정리할지(작게 주면 기록 정리 경로까지 시험)입니다. API 크레딧이 조금 듭니다.
