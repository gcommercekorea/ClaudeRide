package kr.clauderide.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLEncoder;

/** The settings screen: setup steps, starting a conversation, options, updates, log and learned notes. */
public class MainActivity extends Activity {

    static final String PREFS = "cfg";
    static final String KEY_API = "api_key";
    static final String KEY_MODEL = "model";
    static final String DEFAULT_MODEL = "claude-haiku-5-5";

    private static final String[][] MODELS = {
            {"claude-haiku-5-5", "Haiku 5.5", "추천 · 가장 빠르고 저렴해요"},
            {"claude-sonnet-5-6", "Sonnet 5.6", "조금 느리지만 더 정확해요"},
            {"claude-opus-5-6", "Opus 5.6", "가장 똑똑하지만 비싸요"},
    };
    private static final int REQ_MIC = 2, REQ_FIX_SPEECH = 3;
    private EditText fixBox;
    private TextView fixStatus, fixHistory;

    // Palette
    private static final int BG = 0xFFF7F3EE, CARD = 0xFFFFFFFF, INK = 0xFF1F1B16, SUB = 0xFF6F675E,
            LINE = 0xFFE6DED4, ACCENT = 0xFFD97757, ACCENT_DARK = 0xFFC2613F, ACCENT_SOFT = 0xFFFCEDE6,
            OK = 0xFF23864E, OK_SOFT = 0xFFE3F4EA, BAD = 0xFFC93C33, BAD_SOFT = 0xFFFBE7E5, FIELD = 0xFFFFFCF9;

    private SharedPreferences prefs;
    private TextView readiness, serviceChip, micChip, keyChip, ghChip, usage, updateState, logView, learnedView;
    private LinearLayout historyList;
    private View serviceButton, micButton;
    private EditText keyBox, commandBox, ghBox;
    private TextView updateButton;
    private Updater.Info pendingUpdate;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------------------------ building blocks

    private GradientDrawable rounded(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), strokeColor);
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    private LinearLayout.LayoutParams wide(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMarginDp);
        return lp;
    }

    /** A white rounded card with a numbered title. Returns the card to add content to. */
    private LinearLayout card(LinearLayout root, String number, String title, String subtitle) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 20, LINE, 1));
        c.setElevation(dp(1));
        c.setPadding(dp(18), dp(16), dp(18), dp(18));
        root.addView(c, wide(14));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        if (number != null) {
            TextView n = text(number, 13, Color.WHITE, true);
            n.setGravity(Gravity.CENTER);
            n.setBackground(rounded(ACCENT, 14, 0, 0));
            head.addView(n, new LinearLayout.LayoutParams(dp(26), dp(26)));
        }
        TextView t = text(title, 18, INK, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        tlp.leftMargin = number != null ? dp(10) : 0;
        head.addView(t, tlp);
        c.addView(head);
        if (subtitle != null) c.addView(text(subtitle, 13.5f, SUB, false), wide(6));
        return c;
    }

    /** A small sub-heading inside a card, with an optional status chip on the right. */
    private TextView subhead(LinearLayout parent, String title, boolean withChip, int topDp) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text(title, 15.5f, INK, true), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView chip = null;
        if (withChip) {
            chip = text("", 12.5f, SUB, true);
            chip.setPadding(dp(10), dp(4), dp(10), dp(4));
            row.addView(chip);
        }
        parent.addView(row, wide(topDp));
        return chip;
    }

    private void setChip(TextView chip, boolean ok, String label) {
        if (chip == null) return;
        chip.setText((ok ? "✓ " : "! ") + label);
        chip.setTextColor(ok ? OK : BAD);
        chip.setBackground(rounded(ok ? OK_SOFT : BAD_SOFT, 12, 0, 0));
    }

    private TextView button(LinearLayout parent, String label, boolean primary, View.OnClickListener l) {
        TextView b = text(label, 15.5f, primary ? Color.WHITE : ACCENT_DARK, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setMinHeight(dp(primary ? 52 : 46));
        GradientDrawable shape = rounded(primary ? ACCENT : ACCENT_SOFT, 14, 0, 0);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x33FFFFFF : 0x22D97757), shape, null));
        b.setClickable(true);
        b.setOnClickListener(l);
        parent.addView(b, wide(10));
        return b;
    }

    /** A quiet text button (for less common actions). */
    private TextView link(LinearLayout parent, String label, int color, View.OnClickListener l) {
        TextView b = text(label, 14, color, true);
        b.setPadding(dp(4), dp(10), dp(4), dp(6));
        b.setOnClickListener(l);
        parent.addView(b, wide(2));
        return b;
    }

    /**
     * A clearly visible input box: rounded, orange border when active, with a "붙여넣기" button inside.
     */
    private EditText field(LinearLayout parent, String hint, String value, boolean secret) {
        LinearLayout box = new LinearLayout(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(14), dp(4), dp(6), dp(4));
        GradientDrawable idle = rounded(FIELD, 14, 0xFFD9CFC4, 1.5f);
        GradientDrawable active = rounded(Color.WHITE, 14, ACCENT, 2);
        box.setBackground(idle);
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFFA79E94);
        e.setTextColor(INK);
        e.setTextSize(15);
        e.setBackground(null);
        e.setSingleLine(true);
        e.setPadding(0, dp(10), 0, dp(10));
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            e.setSingleLine(true);
        }
        e.setText(value);
        e.setOnFocusChangeListener((v, has) -> box.setBackground(has ? active : idle));
        box.addView(e, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView paste = text("붙여넣기", 13, ACCENT_DARK, true);
        paste.setGravity(Gravity.CENTER);
        paste.setPadding(dp(12), dp(8), dp(12), dp(8));
        paste.setBackground(rounded(ACCENT_SOFT, 10, 0, 0));
        paste.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            ClipData clip = cm == null ? null : cm.getPrimaryClip();
            CharSequence s = clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).coerceToText(this) : null;
            if (s == null || s.toString().trim().isEmpty()) {
                Toast.makeText(this, "복사된 내용이 없어요", Toast.LENGTH_SHORT).show();
                return;
            }
            e.setText(s.toString().trim());
            e.setSelection(e.getText().length());
            e.requestFocus();
        });
        box.addView(paste);
        parent.addView(box, wide(10));
        return e;
    }

    /** A setting row: title and explanation on the left, an on/off switch on the right. */
    private Switch toggle(LinearLayout parent, String title, String desc, boolean on, Switch.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 15, INK, true));
        if (desc != null) texts.addView(text(desc, 12.5f, SUB, false), wide(2));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        tlp.rightMargin = dp(10);
        row.addView(texts, tlp);
        Switch s = new Switch(this);
        s.setChecked(on);
        int[][] states = {{android.R.attr.state_checked}, {}};
        s.setThumbTintList(new ColorStateList(states, new int[]{ACCENT, 0xFFF3EFEA}));
        s.setTrackTintList(new ColorStateList(states, new int[]{0x88D97757, 0xFFCFC6BB}));
        s.setOnCheckedChangeListener(l);
        row.addView(s);
        row.setOnClickListener(v -> s.toggle());
        View divider = new View(this);
        divider.setBackgroundColor(0xFFF0EAE3);
        parent.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        parent.addView(row, wide(0));
        return s;
    }

    /** A soft box for multi-line content (log, learned notes). */
    private TextView box(LinearLayout parent, int bg, boolean mono) {
        TextView t = text("", mono ? 11.5f : 14, INK, false);
        if (mono) t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(14), dp(12), dp(14), dp(12));
        t.setBackground(rounded(bg, 14, 0, 0));
        parent.addView(t, wide(12));
        return t;
    }

    /** "사용법 보기 ▾" that opens a short help text. */
    private void foldout(LinearLayout parent, String label, String body) {
        TextView open = link(parent, label + "  ▾", ACCENT_DARK, null);
        TextView content = text(body, 13.5f, SUB, false);
        content.setPadding(dp(14), dp(12), dp(14), dp(12));
        content.setBackground(rounded(0xFFF8F4EF, 14, 0, 0));
        content.setVisibility(View.GONE);
        parent.addView(content, wide(4));
        open.setOnClickListener(v -> {
            boolean show = content.getVisibility() != View.VISIBLE;
            content.setVisibility(show ? View.VISIBLE : View.GONE);
            open.setText(label + (show ? "  ▴" : "  ▾"));
        });
    }

    private void applyServicePrefs() {
        if (AgentService.instance != null) AgentService.instance.applyPrefs();
    }

    // ------------------------------------------------------------------------------------ screen

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        RunLog.init(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(48));
        scroll.addView(root);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_spark_orange);
        header.addView(logo, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("Claude Ride", 26, INK, true));
        titles.addView(text("말로 시키면 Claude가 화면을 보고 대신 써 줘요", 13.5f, SUB, false));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        hlp.leftMargin = dp(12);
        header.addView(titles, hlp);
        root.addView(header);
        readiness = text("", 14, INK, true);
        readiness.setPadding(dp(14), dp(10), dp(14), dp(10));
        root.addView(readiness, wide(14));

        // Improve the app: type or say what to fix, send, and a new version is built right away.
        LinearLayout fix = card(root, null, "💬 Claude Ride 고치기",
                "고쳤으면 하는 점을 적거나 말로 하고 보내면, 바로 반영돼서 보통 5~10분 뒤 새 버전이 나와요.");
        fixBox = field(fix, "예: 유튜브 검색할 때 검색창을 못 찾아요", "", false);
        fixBox.setSingleLine(false);
        fixBox.setMinLines(2);
        fixBox.setMaxLines(6);
        fixBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        button(fix, "🎤  말로 하기", false, v -> {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "무엇을 고칠까요? 말씀해 주세요");
            try {
                startActivityForResult(i, REQ_FIX_SPEECH);
            } catch (Exception e) {
                Toast.makeText(this, "이 폰에서 음성 입력을 쓸 수 없어요", Toast.LENGTH_SHORT).show();
            }
        });
        button(fix, "보내고 바로 업데이트", true, v -> sendFix());
        fixStatus = text("", 13.5f, SUB, false);
        fixStatus.setVisibility(View.GONE);
        fix.addView(fixStatus, wide(10));
        fixHistory = text("", 12.5f, SUB, false);
        fix.addView(fixHistory, wide(10));

        // ①②③ Setup
        LinearLayout setup = card(root, "1", "시작 준비", "처음 한 번만 하면 돼요. 세 가지가 모두 초록색이면 준비 끝!");
        serviceChip = subhead(setup, "① 접근성 권한 (화면 보고 누르기)", true, 16);
        serviceButton = button(setup, "접근성 설정 열기", false,
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        micChip = subhead(setup, "② 마이크 권한 (말로 대화하기)", true, 18);
        micButton = button(setup, "마이크 권한 허용", false,
                v -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC));
        keyChip = subhead(setup, "③ Claude API 키", true, 18);
        setup.addView(text("console.anthropic.com → API Keys에서 만든 키 (sk-ant-…)", 12.5f, SUB, false), wide(4));
        keyBox = field(setup, "여기에 API 키 붙여넣기", prefs.getString(KEY_API, ""), true);
        button(setup, "API 키 저장", true, v -> {
            String k = keyBox.getText().toString().trim();
            if (k.startsWith("github_pat_")) {
                Toast.makeText(this, "이건 GitHub 토큰이에요. 아래 ⑧번 칸에 넣어 주세요", Toast.LENGTH_LONG).show();
                return;
            }
            prefs.edit().putString(KEY_API, k).apply();
            Toast.makeText(this, k.isEmpty() ? "키를 지웠어요" : "저장했어요", Toast.LENGTH_SHORT).show();
            refresh();
        });

        // ④ Model
        LinearLayout modelCard = card(root, "4", "모델",
                "Claude의 어떤 버전을 쓸지 골라요. 새 버전(예: 5.6 → 5.7)이 나오면 대화 시작 때 자동으로 최신 버전을 써요.");
        RadioGroup group = new RadioGroup(this);
        String current = prefs.getString(KEY_MODEL, DEFAULT_MODEL);
        for (int i = 0; i < MODELS.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(1000 + i);
            r.setText(MODELS[i][1] + "  ·  " + MODELS[i][2]);
            r.setTextColor(INK);
            r.setTextSize(14.5f);
            r.setButtonTintList(ColorStateList.valueOf(ACCENT));
            r.setPadding(dp(6), dp(10), dp(6), dp(10));
            group.addView(r);
            String fam = ModelPicker.family(MODELS[i][0]);
            if (MODELS[i][0].equals(current) || (fam != null && fam.equals(ModelPicker.family(current))))
                r.setChecked(true);
        }
        group.setOnCheckedChangeListener((g, id) -> prefs.edit().putString(KEY_MODEL, MODELS[id - 1000][0]).apply());
        modelCard.addView(group, wide(6));

        // ⑤ Conversation
        LinearLayout talk = card(root, "5", "Claude와 대화하기",
                "대화를 시작하면 위쪽에 작은 막대(음성 막대 | ■)가 생겨요. 그동안은 그냥 말하면 돼요.");
        button(talk, "▶  대화 시작", true, v -> run(""));
        foldout(talk, "부르는 방법 · 사용법 보기",
                "• 시작: 이 버튼, 화면 가장자리 주황 아이콘, \"클로드\"라고 부르기, 빠른 설정의 'Claude' 타일, 홈 화면 위젯 'Claude 대화'\n"
                + "• 일하는 중에도 말하면 바로 반영해요 (\"아니 그거 말고 …\"). \"멈춰\"는 하던 일만 멈춰요.\n"
                + "• 끝내기: 위쪽 ■, \"대화 끝\", 또는 3분 동안 말이 없으면 저절로 끝나요.\n"
                + "• 말하다 잠깐 쉬어도 끊지 않고 끝까지 들어요.");
        commandBox = field(talk, "글로 시작하기 (예: 유튜브 열고 날씨 검색해 줘)", "", false);
        button(talk, "이 내용으로 대화 시작", false, v -> {
            if (commandBox.getText().toString().trim().isEmpty()) {
                Toast.makeText(this, "할 일을 적어 주세요", Toast.LENGTH_SHORT).show();
                return;
            }
            run(commandBox.getText().toString());
        });
        usage = text("", 12.5f, SUB, false);
        talk.addView(usage, wide(10));

        LinearLayout options = card(root, null, "듣기 · 화면 설정", null);
        Switch listen = toggle(options, "\"클로드\"라고 부르면 대화 시작", "켜 두면 이름을 듣기 위해 마이크가 켜져 있어서 폰 위쪽에 마이크 표시가 떠요. 녹음 파일은 만들지 않고, '클로드'라고 부르지 않은 말은 Claude에게 보내지 않아요. 화면이 꺼지거나 잠겼을 때, 이 앱 화면을 볼 때, 음악이 나올 때는 마이크를 저절로 꺼요",
                prefs.getBoolean(AgentService.KEY_LISTEN, true), (b, on) -> {
                    prefs.edit().putBoolean(AgentService.KEY_LISTEN, on).apply();
                    applyServicePrefs();
                });
        toggle(options, "이름을 부를 때만 시작", "TV·유튜브 소리로 잘못 시작되는 걸 막아요 (추천)",
                prefs.getBoolean(AgentService.KEY_WAKE, true),
                (b, on) -> prefs.edit().putBoolean(AgentService.KEY_WAKE, on).apply());
        toggle(options, "말할 때 끼어들기", "Claude가 말하는 중에 내가 말하면 멈추고 들어요. 스피커 소리가 크면 끄세요",
                prefs.getBoolean(AgentService.KEY_BARGE_IN, true), (b, on) -> {
                    prefs.edit().putBoolean(AgentService.KEY_BARGE_IN, on).apply();
                    applyServicePrefs();
                });
        toggle(options, "음악·영상이 나오면 듣기 쉬기", "유튜브·음악이 끊기지 않게, 재생 중에는 '클로드' 부르기 듣기를 멈춰요 "
                        + "(아이콘을 누르면 대화할 수 있어요). Claude가 노래를 틀면 대화도 끝내요",
                prefs.getBoolean(AgentService.KEY_MEDIA_PAUSE, true),
                (b, on) -> prefs.edit().putBoolean(AgentService.KEY_MEDIA_PAUSE, on).apply());
        toggle(options, "'띠링' 소리 끄기", "말이 없을 때 반복되는 음성 인식 시작음을 없애요",
                prefs.getBoolean(AgentService.KEY_MUTE_BEEP, true), (b, on) -> {
                    prefs.edit().putBoolean(AgentService.KEY_MUTE_BEEP, on).apply();
                    applyServicePrefs();
                });
        toggle(options, "작업 중 '틱틱' 효과음 끄기", "기본으로 꺼져 있어요. 대화 동안 터치음·음성 인식 효과음·알림음을 꺼요 (끝나면 원래대로). 소리를 듣고 싶으면 이 스위치를 끄세요",
                prefs.getBoolean(AgentService.KEY_MUTE_TICKS, true), (b, on) -> {
                    prefs.edit().putBoolean(AgentService.KEY_MUTE_TICKS, on).apply();
                    applyServicePrefs();
                });
        toggle(options, "작은 아이콘 숨기기", "부를 때만 나타나요 (위의 '클로드라고 부르면'이 켜져 있어야 해요)",
                prefs.getBoolean(AgentService.KEY_HIDE_BUBBLE, false), (b, on) -> {
                    prefs.edit().putBoolean(AgentService.KEY_HIDE_BUBBLE, on).apply();
                    if (on && !listen.isChecked()) listen.setChecked(true);
                    applyServicePrefs();
                });

        // ⑥ Update
        LinearLayout upd = card(root, "6", "업데이트", null);
        Updater.rememberInstalled(this);
        updateState = text(Updater.currentText(this), 14.5f, INK, false);
        upd.addView(updateState, wide(8));
        updateButton = button(upd, "업데이트 확인", false, v -> onUpdateButton());
        upd.addView(text(Updater.earlierText(this), 12.5f, SUB, false), wide(8));

        // ⑦ Log and error report
        LinearLayout logCard = card(root, "7", "실행 기록 · 오류 보고",
                "잘 안 됐을 때 '오류 보고하기'를 누르면 기록이 GitHub에 올라가고, 고친 버전이 나오면 ⑥에서 받을 수 있어요.");
        logView = box(logCard, 0xFFF4EFE9, true);
        logView.setMaxLines(14);
        logView.setEllipsize(TextUtils.TruncateAt.START);
        button(logCard, "오류 보고하기 (GitHub)", false, v -> report());
        link(logCard, "기록 복사", SUB, v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Claude Ride 기록", RunLog.text()));
            Toast.makeText(this, "복사했어요", Toast.LENGTH_SHORT).show();
        });
        link(logCard, "기록 지우기", BAD, v -> { RunLog.clear(); refresh(); });

        // ⑧ Learned notes and self-upgrade
        LinearLayout learnCard = card(root, "8", "Claude가 배운 것",
                "대화가 끝날 때마다 내가 고쳐 준 것·실수·선호를 정리해 두고, 다음 대화부터 지켜요.");
        toggle(learnCard, "대화가 끝나면 자동으로 정리하기", "끝날 때 짧은 API 호출이 한 번 더 있어요",
                prefs.getBoolean(Agent.KEY_AUTO_LEARN, true),
                (b, on) -> prefs.edit().putBoolean(Agent.KEY_AUTO_LEARN, on).apply());
        learnedView = box(learnCard, ACCENT_SOFT, false);
        ghChip = subhead(learnCard, "GitHub 토큰 (스스로 업그레이드)", true, 18);
        learnCard.addView(text("저장해 두면 배운 점과 '업데이트해줘' 요청이 GitHub에 자동으로 올라가고, "
                + "매일 저녁 20:13(KST)에 새 버전으로 나와요. 토큰은 이 폰에만 저장돼요.", 12.5f, SUB, false), wide(4));
        ghBox = field(learnCard, "여기에 GitHub 토큰 붙여넣기 (github_pat_…)", prefs.getString(GitHubReporter.KEY_TOKEN, ""), true);
        button(learnCard, "GitHub 토큰 저장", true, v -> {
            String t = ghBox.getText().toString().trim();
            if (t.startsWith("sk-ant-")) {
                Toast.makeText(this, "이건 Claude API 키예요. 위의 ③번 칸에 넣어 주세요", Toast.LENGTH_LONG).show();
                return;
            }
            prefs.edit().putString(GitHubReporter.KEY_TOKEN, t).apply();
            Toast.makeText(this, t.isEmpty() ? "토큰을 지웠어요" : "저장했어요", Toast.LENGTH_SHORT).show();
            refresh();
        });
        button(learnCard, "지금 지침 파일에 넣기 (GitHub)", false, v -> reportLearned());
        link(learnCard, "바로 전 상태로 되돌리기", SUB, v -> {
            Toast.makeText(this, SessionLearner.undo(this) ? "되돌렸어요" : "되돌릴 이전 내용이 없어요", Toast.LENGTH_SHORT).show();
            refresh();
        });
        link(learnCard, "배운 것 모두 지우기", BAD, v -> { SessionLearner.clear(this); refresh(); });

        // ⑨ Conversation history (on this phone only)
        LinearLayout historyCard = card(root, "9", "대화 기록",
                "나눈 말과 한 일의 요약을 날짜(KST)별로 이 폰에만 저장해요. 다음 대화에서 \"아까 하던 거 이어서 해 줘\"라고 하면 이어서 해요. "
                        + "비밀번호·계좌번호·금액 같은 숫자는 가리고, GitHub 등 밖으로 올리지 않아요. 30일 지난 기록은 자동으로 지워져요.");
        toggle(historyCard, "대화 기록 저장하기", "끝날 때 요약용 짧은 API 호출이 한 번 더 있어요",
                prefs.getBoolean(ConversationLog.KEY_SAVE, true),
                (b, on) -> prefs.edit().putBoolean(ConversationLog.KEY_SAVE, on).apply());
        historyList = new LinearLayout(this);
        historyList.setOrientation(LinearLayout.VERTICAL);
        historyCard.addView(historyList, wide(8));
        link(historyCard, "대화 기록 모두 지우기", BAD, v -> new AlertDialog.Builder(this)
                .setMessage("저장된 대화 기록을 모두 지울까요?")
                .setPositiveButton("모두 지우기", (d, w) -> { ConversationLog.clearAll(this); refresh(); })
                .setNegativeButton("취소", null)
                .show());

        TextView foot = text("실행하는 동안 화면 캡처가 Claude API로 전송되고, 쓴 만큼 API 크레딧이 빠져요.", 12, SUB, false);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, wide(18));

        setContentView(scroll);
        // Light status bar icons on the cream background. Only after setContentView: before it the window has no
        // decor view yet and getInsetsController() crashes (this crashed v0.5.107–0.5.113 on start).
        try {
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
            WindowInsetsController wic = getWindow().getDecorView().getWindowInsetsController();
            if (wic != null) wic.setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        } catch (Exception ignored) { }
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
            updateState.setText("🔔 새 버전 " + info.versionName + "이 있어요!" + (note.isEmpty() ? "" : "\n\n" + note));
            updateButton.setText("지금 업데이트");
            updateButton.setTextColor(Color.WHITE);
            updateButton.setBackground(rounded(ACCENT, 14, 0, 0));
        } else if (asked) {
            updateState.setText("최신 버전이에요 ✓\n" + Updater.currentText(this));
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
        for (String line : log.split("\n")) {
            if (line.contains("🗣 ")) { command = line.substring(line.indexOf("🗣 ") + 3); break; }
            if (line.startsWith("명령: ")) { command = line.substring(4); break; }
        }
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
        if (GitHubReporter.enabled(this)) {
            new Thread(() -> {
                String msg;
                try {
                    GitHubReporter.post(this, "[배운 점] 지침 파일에 반영 요청 " + GitHubReporter.nowKst(), body);
                    msg = "GitHub에 올렸어요. 오늘 저녁 20:13(KST)에 반영돼요";
                } catch (Exception e) {
                    msg = "올리지 못했어요: " + e.getMessage();
                }
                String m = msg;
                runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
            }).start();
            return;
        }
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
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_FIX_SPEECH || res != RESULT_OK || data == null) return;
        java.util.ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (r == null || r.isEmpty()) return;
        String cur = fixBox.getText().toString().trim();
        fixBox.setText(cur.isEmpty() ? r.get(0) : cur + " " + r.get(0));
        fixBox.setSelection(fixBox.getText().length());
        Toast.makeText(this, "확인하고 '보내고 바로 업데이트'를 눌러 주세요", Toast.LENGTH_SHORT).show();
    }

    /** Sends the improvement request as a GitHub issue; the auto-update workflow builds a new version from it. */
    private void sendFix() {
        String req = fixBox.getText().toString().trim();
        if (req.length() < 4) {
            Toast.makeText(this, "고칠 점을 조금 더 자세히 적어 주세요", Toast.LENGTH_SHORT).show();
            return;
        }
        String log = RunLog.lastRun();
        if (log.length() > 2500) log = "…" + log.substring(log.length() - 2500);
        String title = "[개선 요청] " + (req.length() > 60 ? req.substring(0, 60) + "…" : req).replace('\n', ' ');
        String body = "## 개선 요청 (앱 화면에서 직접 보냄)\n" + req + "\n\n## 최근 실행 기록\n```\n" + log + "\n```\n";
        if (!GitHubReporter.enabled(this)) {
            try {
                String url = "https://github.com/" + Updater.repo(this) + "/issues/new?labels=auto-report&title="
                        + enc(title) + "&body=" + enc(body);
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                Toast.makeText(this, "GitHub 화면에서 'Create'를 눌러 주세요 (⑧에 토큰을 넣으면 이 단계가 없어져요)",
                        Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "브라우저를 열 수 없어요: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        fixStatus.setVisibility(View.VISIBLE);
        fixStatus.setText("보내는 중…");
        new Thread(() -> {
            String msg;
            boolean ok;
            try {
                GitHubReporter.post(this, title, body);
                msg = "✓ 보냈어요. 지금 반영하고 있어요 — 보통 5~10분 뒤 ⑥ 업데이트에 새 버전이 떠요. 나오면 알려 드릴게요.";
                ok = true;
            } catch (Exception e) {
                msg = "보내지 못했어요: " + e.getMessage();
                ok = false;
            }
            String m = msg;
            boolean sent = ok;
            runOnUiThread(() -> {
                fixStatus.setText(m);
                fixStatus.setTextColor(sent ? OK : BAD);
                if (sent) {
                    fixBox.setText("");
                    RunLog.add("📝 개선 요청 (앱 화면): " + req);
                    if (AgentService.instance != null) AgentService.instance.watchForUpdate();
                    loadFixHistory();
                }
            });
        }).start();
    }

    /** Shows the last few improvement requests and whether they were applied. */
    private void loadFixHistory() {
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("https://api.github.com/repos/"
                        + Updater.repo(this) + "/issues?state=all&per_page=20").openConnection();
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "ClaudeRide-app");
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                org.json.JSONArray arr = new org.json.JSONArray(ClaudeClient.read(c.getInputStream()));
                int n = 0;
                for (int i = 0; i < arr.length() && n < 3; i++) {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    String t = o.optString("title");
                    if (!t.startsWith("[개선 요청]") && !t.startsWith("[오류 보고]")) continue;
                    n++;
                    boolean done = "closed".equals(o.optString("state"));
                    t = t.replaceFirst("^\\[[^\\]]+\\]\\s*", "");
                    if (t.length() > 40) t = t.substring(0, 40) + "…";
                    sb.append(done ? "✓ 반영됨  " : "⏳ 처리 중  ").append(t).append('\n');
                }
            } catch (Exception ignored) { }
            String text = sb.length() == 0 ? "" : "최근 요청\n" + sb.toString().trim();
            runOnUiThread(() -> fixHistory.setText(text));
        }).start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        AgentService.setAppScreenOpen(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentService.setAppScreenOpen(true);
        loadFixHistory();
        refresh();
        Updater.check(this, false, info -> showUpdate(info, false));
    }

    /** Updates every status chip and box. */
    private void refresh() {
        boolean service = AgentService.instance != null;
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        String key = prefs.getString(KEY_API, "");
        boolean keyOk = key.startsWith("sk-ant-");
        setChip(serviceChip, service, service ? "켜짐" : "꺼짐");
        setChip(micChip, mic, mic ? "허용됨" : "필요해요");
        setChip(keyChip, keyOk, keyOk ? "저장됨" : key.isEmpty() ? "없어요" : "확인 필요");
        serviceButton.setVisibility(service ? View.GONE : View.VISIBLE);
        micButton.setVisibility(mic ? View.GONE : View.VISIBLE);
        boolean gh = GitHubReporter.enabled(this);
        setChip(ghChip, gh, gh ? "연결됨" : "없어요");

        int missing = (service ? 0 : 1) + (mic ? 0 : 1) + (keyOk ? 0 : 1);
        if (missing == 0) {
            readiness.setText("✓  준비 완료 · \"클로드\"라고 부르거나 아래 '대화 시작'을 눌러 보세요");
            readiness.setTextColor(OK);
            readiness.setBackground(rounded(OK_SOFT, 14, 0, 0));
        } else {
            readiness.setText("설정이 " + missing + "개 남았어요 · 아래 ①번 칸을 봐 주세요");
            readiness.setTextColor(ACCENT_DARK);
            readiness.setBackground(rounded(ACCENT_SOFT, 14, 0, 0));
        }

        if (Agent.lastSteps > 0)
            usage.setText("지난 대화: " + Agent.lastSteps + "단계 · 입력 " + Agent.lastInputTokens
                    + " / 출력 " + Agent.lastOutputTokens + " 토큰");
        String last = RunLog.lastRun().trim();
        if (last.length() > 3000) last = "…" + last.substring(last.length() - 3000);
        logView.setText(last.isEmpty() ? "(아직 실행 기록이 없어요)"
                : (RunLog.lastRunFailed() ? "❌ 마지막 실행에 문제가 있었어요\n\n" : "") + last);
        String notes = SessionLearner.notes(this);
        learnedView.setText(notes.isEmpty() ? "아직 없어요. 대화를 한 번 끝내면 여기에 쌓여요." : notes);
        learnedView.setTextColor(notes.isEmpty() ? SUB : INK);
        refreshHistory();
    }

    /** One row per day in ⑨; tapping a day shows it with "이 날 지우기". */
    private void refreshHistory() {
        if (historyList == null) return;
        historyList.removeAllViews();
        java.util.List<String> days = ConversationLog.days(this);
        if (days.isEmpty()) {
            historyList.addView(text("아직 없어요. 대화를 한 번 끝내면 여기에 쌓여요.", 14, SUB, false), wide(4));
            return;
        }
        for (String day : days) {
            link(historyList, "📅 " + day + " · 대화 " + ConversationLog.sessionCount(this, day) + "개  ›", ACCENT_DARK,
                    v -> showHistoryDay(day));
        }
    }

    private void showHistoryDay(String day) {
        String body = ConversationLog.day(this, day);
        new AlertDialog.Builder(this)
                .setTitle(day + " (KST)")
                .setMessage(body.isEmpty() ? "(기록이 없어요)" : body)
                .setPositiveButton("닫기", null)
                .setNegativeButton("이 날 지우기", (d, w) -> {
                    ConversationLog.deleteDay(this, day);
                    Toast.makeText(this, day + " 기록을 지웠어요", Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        refresh();
    }

    private void run(String command) {
        command = command.trim();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "마이크 권한을 먼저 허용해 주세요 (①번 칸)", Toast.LENGTH_LONG).show();
            return;
        }
        if (prefs.getString(KEY_API, "").isEmpty()) {
            Toast.makeText(this, "API 키를 먼저 저장해 주세요 (③번 칸)", Toast.LENGTH_LONG).show();
            return;
        }
        AgentService svc = AgentService.instance;
        if (svc == null) {
            Toast.makeText(this, "접근성 권한을 먼저 켜 주세요 (①번 칸)", Toast.LENGTH_LONG).show();
            return;
        }
        svc.startSession(command.isEmpty() ? null : command);
        moveTaskToBack(true);
    }
}
