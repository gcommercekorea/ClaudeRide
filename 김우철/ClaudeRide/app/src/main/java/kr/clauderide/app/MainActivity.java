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
    private TextView serviceState, micState, usage, updateState, logView;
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

        label(root, "5. 명령하기", 18, true);
        TextView tip = label(root, "\"클로드\"라고 부르면 화면 가운데에 주황색 동그라미가 나타나서 듣고 있어요. 이어서 할 일을 말하세요.\n"
                + "• 한 번에 \"클로드, 유튜브 열어 줘\"라고 해도 되고, \"클로드\"만 부른 뒤 잠깐 있다가 말해도 돼요.\n"
                + "• 화면 가장자리의 작은 주황 아이콘: 누르면 부르기, 일하는 중(빙글빙글)에 누르면 멈춤, 길게 누르면 듣기 끄기/켜기, 끌어서 옮기기.\n"
                + "• 실행 중에 \"멈춰\" / \"그만\"이라고 해도 멈춰요. \"듣기 꺼\"라고 하면 듣기가 꺼져요.\n"
                + "• Claude가 누르는 곳에는 주황색 화살표가 움직여서 보여 줘요.", 13, false);
        tip.setPadding(0, 0, 0, dp(4));
        CheckBox listen = new CheckBox(this);
        listen.setText("계속 듣기 (\"클로드\"라고 부르면 대답해요)");
        listen.setChecked(prefs.getBoolean(AgentService.KEY_LISTEN, true));
        listen.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_LISTEN, on).apply();
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(listen);
        CheckBox wake = new CheckBox(this);
        wake.setText("'클로드'라고 부를 때만 실행 (추천: TV·유튜브 소리나 옆 사람 말로 잘못 실행되는 걸 막아요)");
        wake.setChecked(prefs.getBoolean(AgentService.KEY_WAKE, true));
        wake.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(AgentService.KEY_WAKE, on).apply());
        root.addView(wake);
        CheckBox hide = new CheckBox(this);
        hide.setText("작은 아이콘 숨기기 (부를 때만 동그라미가 나타나요. 계속 듣기가 켜져 있어야 해요)");
        hide.setChecked(prefs.getBoolean(AgentService.KEY_HIDE_BUBBLE, false));
        hide.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(AgentService.KEY_HIDE_BUBBLE, on).apply();
            if (on && !prefs.getBoolean(AgentService.KEY_LISTEN, true)) listen.setChecked(true);
            if (AgentService.instance != null) AgentService.instance.applyPrefs();
        });
        root.addView(hide);
        commandBox = new EditText(this);
        commandBox.setHint("예: 유튜브 열고 날씨 검색해 줘");
        root.addView(commandBox);
        button(root, "🎤 말로 명령", v -> {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "무엇을 할까요?");
            try {
                startActivityForResult(i, REQ_SPEECH);
            } catch (Exception e) {
                Toast.makeText(this, "음성 인식을 쓸 수 없어요", Toast.LENGTH_SHORT).show();
            }
        });
        button(root, "▶ 실행", v -> run(commandBox.getText().toString()));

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
        if (command.isEmpty()) {
            Toast.makeText(this, "명령을 입력해 주세요", Toast.LENGTH_SHORT).show();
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
        svc.startTask(command);
        moveTaskToBack(true);
    }
}
