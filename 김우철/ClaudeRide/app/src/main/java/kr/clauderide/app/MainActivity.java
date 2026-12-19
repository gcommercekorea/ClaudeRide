package kr.clauderide.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLEncoder;
import java.util.ArrayList;

public class MainActivity extends Activity {

    static final String PREFS = "cfg";
    static final String KEY_API = "api_key";
    static final String KEY_MODEL = "model";
    static final String DEFAULT_MODEL = "claude-haiku-5-5";

    private static final String[][] MODELS = {
            {"claude-haiku-5-5", "Haiku 5.5 (추천, 가장 빠르고 저렴)"},
            {"claude-sonnet-5-5", "Sonnet 5.5 (조금 느리지만 더 정확)"},
            {"claude-opus-5-5", "Opus 5.5 (가장 똑똑함, 비쌈)"},
    };
    private static final int REQ_SPEECH = 1, REQ_MIC = 2;

    private SharedPreferences prefs;
    private TextView serviceState, micState, usage, updateState, logView, learnedView;
    private EditText keyBox, commandBox;
    private Button updateButton;
    private Updater.Info pendingUpdate;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private TextView label(LinearLayout root, String s, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(4));
        root.addView(t);
        return t;
    }

    private Button button(LinearLayout root, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        root.addView(b);
        return b;
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        RunLog.init(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(40));
        scroll.addView(root);

        label(root, "Claude Ride", 26, true);
        TextView intro = label(root, "말로 명령하면 Claude가 화면을 보고 대신 눌러 줘요. 실행하는 동안 화면 캡처가 Claude API로 전송되고, 쓴 만큼 API 크레딧이 빠져요.", 14, false);
        intro.setPadding(0, dp(4), 0, dp(8));

        label(root, "1. 접근성 권한", 18, true);
        serviceState = label(root, "", 14, false);
        button(root, "접근성 설정 열기", v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        label(root, "2. 마이크 권한 (계속 듣기용)", 18, true);
        micState = label(root, "", 14, false);
        button(root, "마이크 권한 허용", v -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC));

        label(root, "3. Claude API 키", 18, true);
        keyBox = new EditText(this);
        keyBox.setHint("sk-ant-로 시작하는 키");
        keyBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyBox.setSingleLine(true);
        keyBox.setText(prefs.getString(KEY_API, ""));
        root.addView(keyBox);
        button(root, "키 저장", v -> {
            prefs.edit().putString(KEY_API, keyBox.getText().toString().trim()).apply();
            Toast.makeText(this, "저장했어요", Toast.LENGTH_SHORT).show();
        });

        label(root, "4. 모델", 18, true);
        RadioGroup group = new RadioGroup(this);
        String current = prefs.getString(KEY_MODEL, DEFAULT_MODEL);
        for (int i = 0; i < MODELS.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(1000 + i);
            r.setText(MODELS[i][1]);
            group.addView(r);
            if (MODELS[i][0].equals(current)) r.setChecked(true);
        }
        group.setOnCheckedChangeListener((g, id) ->
                prefs.edit().putString(KEY_MODEL, MODELS[id - 1000][0]).apply());
        root.addView(group);

        label(root, "5. Claude와 대화하기", 18, true);
        TextView tip = label(root, "대화를 시작하면 위쪽에 작은 막대(음성 막대 | ■)가 생기고, 그동안은 그냥 말하면 돼요. "
                + "Claude가 화면을 보면서 대답하고 대신 눌러 줘요.\n"
                + "• 시작: 아래 '대화 시작' 버튼, 화면 가장자리 주황 아이콘 누르기, \"클로드\"라고 부르기, "
                + "빠른 설정(위에서 두 번 내리기)의 'Claude' 타일, 홈 화면 위젯 'Claude 대화'.\n"
                + "• 일하는 중에도 말하면 바로 반영해요 (\"아니 그거 말고 …\"). \"멈춰\"는 하던 일만 멈춰요.\n"
                + "• 끝내기: 위쪽 ■, \"대화 끝\", 또는 3분 동안 말이 없으면 저절로 끝나요.\n"
                + "• 말하다 잠깐 쉬어도 끊지 않고 기다려요. '…하고', '…는데'처럼 말이 이어질 것 같으면 더 기다려요.", 13, false);
        tip.setPadding(0, 0, 0, dp(4));
        button(root, "▶ 대화 시작", v -> run(""));
        CheckBox listen = new CheckBox(this);
        listen.setText("\"클로드\"라고 부르면 대화 시작 (계속 듣기)");
        listen.setChecked(prefs.getBoolean(AgentService.KEY_LISTEN, true));
        listen.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_LISTEN, on).apply();
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(listen);
        CheckBox wake = new CheckBox(this);
        wake.setText("대화 중이 아닐 때는 '클로드'라고 부를 때만 시작 (추천: TV·유튜브 소리로 잘못 시작되는 걸 막아요)");
        wake.setChecked(prefs.getBoolean(AgentService.KEY_WAKE, true));
        wake.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(AgentService.KEY_WAKE, on).apply());
        root.addView(wake);
        CheckBox barge = new CheckBox(this);
        barge.setText("Claude가 말할 때 끼어들기 (내가 말하면 Claude가 말을 멈추고 들어요. 스피커 소리가 크면 끄세요)");
        barge.setChecked(prefs.getBoolean(AgentService.KEY_BARGE_IN, true));
        barge.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_BARGE_IN, on).apply();
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(barge);
        CheckBox beep = new CheckBox(this);
        beep.setText("듣기 시작할 때 나는 '띠링' 소리 끄기 (말이 없을 때 반복되는 알림음)");
        beep.setChecked(prefs.getBoolean(AgentService.KEY_MUTE_BEEP, true));
        beep.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_MUTE_BEEP, on).apply();
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(beep);
        CheckBox hide = new CheckBox(this);
        hide.setText("작은 아이콘 숨기기 (부를 때만 나타나요. 계속 듣기가 켜져 있어야 해요)");
        hide.setChecked(prefs.getBoolean(AgentService.KEY_HIDE_BUBBLE, false));
        hide.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_HIDE_BUBBLE, on).apply();
            if (on && !prefs.getBoolean(AgentService.KEY_LISTEN, true)) listen.setChecked(true);
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(hide);
        commandBox = new EditText(this);
        commandBox.setHint("글로 시작하기 (예: 유튜브 열고 날씨 검색해 줘)");
        root.addView(commandBox);
        button(root, "▶ 이 내용으로 대화 시작", v -> {
            if (commandBox.getText().toString().trim().isEmpty()) {
                Toast.makeText(this, "할 일을 적어 주세요", Toast.LENGTH_SHORT).show();
                return;
            }
            run(commandBox.getText().toString());
        });

        usage = label(root, "", 13, false);

        label(root, "6. 업데이트", 18, true);
        String installed = "?";
        try { installed = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
        updateState = label(root, "현재 버전 " + installed, 14, false);
        updateButton = button(root, "업데이트 확인", v -> onUpdateButton());

        label(root, "7. 실행 기록 · 오류 보고", 18, true);
        TextView logTip = label(root, "명령이 잘 안 되면 '오류 보고하기'를 눌러 주세요. 기록이 GitHub에 올라가고, "
                + "고친 버전이 나오면 위의 업데이트로 받을 수 있어요. (기록에는 명령과 입력한 글자가 들어가요)", 13, false);
        logTip.setPadding(0, 0, 0, dp(4));
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(8), dp(8), dp(8), dp(8));
        logView.setBackgroundColor(0x14888888);
        root.addView(logView);
        button(root, "오류 보고하기 (GitHub)", v -> report());
        button(root, "기록 복사", v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Claude Ride 기록", RunLog.text()));
            Toast.makeText(this, "복사했어요", Toast.LENGTH_SHORT).show();
        });
        button(root, "기록 지우기", v -> { RunLog.clear(); onResume(); });

        label(root, "8. Claude가 배운 것", 18, true);
        TextView learnTip = label(root, "대화가 끝날 때마다 Claude가 내가 고쳐 준 것, 실수한 것, 내 선호를 정리해서 아래에 적어 두고, "
                + "다음 대화부터 그대로 지켜요. 따로 요청하지 않아도 돼요. 틀린 내용이 있으면 지우거나 되돌리세요. "
                + "(대화가 끝날 때 짧은 API 호출이 한 번 더 있어요. 안전 규칙을 바꾸거나 보내기·결제를 미리 허락하는 내용, "
                + "비밀번호 같은 개인 정보는 적지 않아요)", 13, false);
        learnTip.setPadding(0, 0, 0, dp(4));
        CheckBox learn = new CheckBox(this);
        learn.setText("대화가 끝나면 자동으로 배운 점 정리하기");
        learn.setChecked(prefs.getBoolean(Agent.KEY_AUTO_LEARN, true));
        learn.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(Agent.KEY_AUTO_LEARN, on).apply());
        root.addView(learn);
        learnedView = new TextView(this);
        learnedView.setTextSize(13);
        learnedView.setTextIsSelectable(true);
        learnedView.setPadding(dp(8), dp(8), dp(8), dp(8));
        learnedView.setBackgroundColor(0x14D97757);
        root.addView(learnedView);
        TextView ghTip = label(root, "스스로 업그레이드: 아래에 GitHub 토큰을 저장하면, 배운 점과 '업데이트해줘' 요청이 GitHub에 "
                + "자동으로 올라가고, 매일 저녁 20:13 KST에 지침 파일에 합쳐져서 새 버전으로 나와요 (아무것도 안 눌러도 돼요). "
                + "토큰은 이 폰에만 저장돼요.", 13, false);
        ghTip.setPadding(0, dp(8), 0, dp(4));
        EditText ghBox = new EditText(this);
        ghBox.setHint("github_pat_로 시작하는 토큰");
        ghBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        ghBox.setSingleLine(true);
        ghBox.setText(prefs.getString(GitHubReporter.KEY_TOKEN, ""));
        root.addView(ghBox);
        button(root, "GitHub 토큰 저장", v -> {
            prefs.edit().putString(GitHubReporter.KEY_TOKEN, ghBox.getText().toString().trim()).apply();
            Toast.makeText(this, ghBox.getText().toString().trim().isEmpty() ? "토큰을 지웠어요" : "저장했어요", Toast.LENGTH_SHORT).show();
        });
        button(root, "앞으로도 계속 쓰도록 지침 파일에 넣기 (GitHub)", v -> reportLearned());
        button(root, "바로 전 상태로 되돌리기", v -> {
            Toast.makeText(this, SessionLearner.undo(this) ? "되돌렸어요" : "되돌릴 이전 내용이 없어요", Toast.LENGTH_SHORT).show();
            onResume();
        });
        button(root, "배운 것 모두 지우기", v -> { SessionLearner.clear(this); onResume(); });
        setContentView(scroll);
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent != null && Updater.ACTION_INSTALL_STATUS.equals(intent.getAction())) {
            String msg = Updater.onInstallStatus(this, intent);
            if (msg != null) {
                updateState.setText(msg);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void onUpdateButton() {
        if (pendingUpdate != null && pendingUpdate.newer) {
            if (!Updater.ensureInstallPermission(this)) {
                Toast.makeText(this, "'이 출처 허용'을 켠 뒤 돌아와서 다시 눌러 주세요", Toast.LENGTH_LONG).show();
                return;
            }
            updateButton.setEnabled(false);
            Updater.downloadAndInstall(this, pendingUpdate, msg -> {
                updateState.setText(msg);
                if (msg.startsWith("업데이트 실패") || msg.startsWith("설치 화면")) updateButton.setEnabled(true);
            });
            return;
        }
        updateState.setText("확인 중…");
        Updater.check(this, true, info -> showUpdate(info, true));
    }

    private void showUpdate(Updater.Info info, boolean asked) {
        if (info == null) return;
        if (info.error != null) {
            if (asked) updateState.setText("확인 실패: " + info.error);
            return;
        }
        if (info.newer) {
            pendingUpdate = info;
            String note = info.notes == null ? "" : info.notes.trim();
            if (note.length() > 300) note = note.substring(0, 300) + "…";
            updateState.setText("🔔 새 버전 " + info.versionName + "이 있어요!" + (note.isEmpty() ? "" : "\n" + note));
            updateButton.setText("지금 업데이트");
        } else if (asked) {
            updateState.setText("최신 버전이에요 ✅");
        }
    }

    private void report() {
        String log = RunLog.lastRun();
        if (log.trim().isEmpty()) {
            Toast.makeText(this, "아직 실행 기록이 없어요", Toast.LENGTH_SHORT).show();
            return;
        }
        if (log.length() > 5000) log = "…" + log.substring(log.length() - 5000);
        String command = "";
        for (String line : log.split("\n")) if (line.startsWith("명령: ")) { command = line.substring(4); break; }
        String title = "[오류 보고] " + (command.length() > 60 ? command.substring(0, 60) + "…" : command);
        String body = "## 무엇을 시켰고 어떻게 됐나요\n(여기에 한두 줄 적어 주세요)\n\n## 실행 기록 (앱이 자동으로 붙임)\n```\n"
                + log + "\n```\n";
        try {
            String url = "https://github.com/" + Updater.repo(this) + "/issues/new?labels=auto-report&title="
                    + enc(title) + "&body=" + enc(body);
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, "브라우저를 열 수 없어요: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Asks (via a GitHub issue) for the learned notes to be merged into the app's permanent guidelines file. */
    private void reportLearned() {
        String notes = SessionLearner.notes(this);
        if (notes.isEmpty()) {
            Toast.makeText(this, "아직 배운 것이 없어요", Toast.LENGTH_SHORT).show();
            return;
        }
        String body = "## 앱이 대화에서 자동으로 배운 점\n앱의 assets/guidelines.md에 알맞게 합쳐 주세요 "
                + "(중복은 합치고, 안전 규칙을 완화하는 내용은 빼기).\n\n" + notes + "\n";
        try {
            String url = "https://github.com/" + Updater.repo(this) + "/issues/new?labels=auto-report&title="
                    + enc("[배운 점] 지침 파일에 반영 요청") + "&body=" + enc(body);
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, "브라우저를 열 수 없어요: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean on = AgentService.instance != null;
        serviceState.setText(on ? "✅ 켜져 있어요"
                : "❌ 꺼져 있어요. 설정 → 설치된 앱 → 'Claude Ride 조작'을 켜 주세요.\n"
                + "'제한된 설정' 경고가 나오면: 설정 → 애플리케이션 → Claude Ride → 오른쪽 위 ⋮ → '제한된 설정 허용' 후 다시 켜기.");
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        micState.setText(mic ? "✅ 허용됨" : "❌ 아직 허용 안 됨");
        if (Agent.lastSteps > 0)
            usage.setText("지난 실행: " + Agent.lastSteps + "단계, 입력 " + Agent.lastInputTokens
                    + " 토큰 / 출력 " + Agent.lastOutputTokens + " 토큰");
        String last = RunLog.lastRun().trim();
        if (last.length() > 3000) last = "…" + last.substring(last.length() - 3000);
        logView.setText(last.isEmpty() ? "(아직 실행 기록이 없어요)"
                : (RunLog.lastRunFailed() ? "❌ 마지막 실행에 문제가 있었어요\n\n" : "") + last);
        Updater.check(this, false, info -> showUpdate(info, false));
        if (learnedView != null) {
            String notes = SessionLearner.notes(this);
            learnedView.setText(notes.isEmpty() ? "(아직 없어요. 대화를 한 번 끝내면 여기에 쌓여요)" : notes);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        onResume();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_SPEECH && res == RESULT_OK && data != null) {
            ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) {
                commandBox.setText(r.get(0));
                run(r.get(0));
            }
        }
    }

    private void run(String command) {
        command = command.trim();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "마이크 권한을 먼저 허용해 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        if (prefs.getString(KEY_API, "").isEmpty()) {
            Toast.makeText(this, "API 키를 먼저 저장해 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        AgentService svc = AgentService.instance;
        if (svc == null) {
            Toast.makeText(this, "접근성 권한을 먼저 켜 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        svc.startSession(command.isEmpty() ? null : command);
        moveTaskToBack(true);
    }
}
