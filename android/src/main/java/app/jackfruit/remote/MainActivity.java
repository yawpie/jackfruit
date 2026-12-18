package app.jackfruit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLException;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(21, 20, 19);
    private static final int SURFACE = Color.rgb(39, 35, 33);
    private static final int TEXT = Color.rgb(251, 242, 236);
    private static final int SUBTLE = Color.rgb(202, 189, 183);
    private static final int ACCENT = Color.rgb(255, 164, 139);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Runnable poll = this::poll;
    private SharedPreferences preferences;
    private Remote remote;
    private boolean foreground;
    private boolean pairing;
    private boolean polling;
    private boolean commandPending;
    private boolean online;
    private boolean playing;
    private boolean hasTrack;
    private boolean hasUpcoming;
    private boolean hasPrevious;
    private boolean loading;
    private String shownQueue;
    private TextView connection;
    private TextView pairHelp;
    private TextView playback;
    private TextView title;
    private TextView artists;
    private SeekBar progress;
    private TextView elapsed;
    private TextView duration;
    private String seekUid;
    private String dragUid;
    private View player;
    private View queue;
    private LinearLayout queueItems;
    private Button pair;
    private ImageButton play;
    private ImageButton previous;
    private ImageButton next;
    private Button add;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("bridge", MODE_PRIVATE);
        remote = Remote.restore(preferences);
        buildScreen();
        connection.setText(remote == null ? R.string.unpaired : R.string.connecting);
        updateControls();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        schedulePoll(0);
    }

    @Override
    protected void onStop() {
        foreground = false;
        online = false;
        main.removeCallbacks(poll);
        updateControls();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void startScanner() {
        new IntentIntegrator(this)
                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt(getString(R.string.scan_prompt))
                .setBeepEnabled(false)
                .setOrientationLocked(false)
                .initiateScan();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        IntentResult scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (scan == null || scan.getContents() == null || remote != null || pairing) {
            return;
        }
        pairing = true;
        connection.setText(R.string.pairing);
        updateControls();
        io.execute(() -> {
            try {
                Remote paired = Remote.pair(scan.getContents());
                main.post(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    paired.save(preferences);
                    remote = paired;
                    pairing = false;
                    connection.setText(R.string.connecting);
                    updateControls();
                    schedulePoll(0);
                });
            } catch (IllegalArgumentException error) {
                main.post(() -> finishPairFailure(R.string.invalid_qr));
            } catch (Exception error) {
                main.post(() -> finishPairFailure(R.string.pair_failed));
            }
        });
    }

    private void finishPairFailure(int message) {
        if (!isDestroyed()) {
            pairing = false;
            connection.setText(message);
            updateControls();
        }
    }

    private void forget(int message) {
        main.removeCallbacks(poll);
        remote = null;
        preferences.edit().clear().apply();
        online = false;
        playing = false;
        hasTrack = false;
        hasUpcoming = false;
        hasPrevious = false;
        loading = false;
        showProgress(null, false);
        shownQueue = null;
        title.setText(R.string.no_track);
        artists.setText("");
        playback.setText(R.string.idle);
        queueItems.removeAllViews();
        connection.setText(message);
        updateControls();
    }

    private void schedulePoll(long delay) {
        main.removeCallbacks(poll);
        if (foreground && remote != null && !commandPending && !polling) {
            main.postDelayed(poll, delay);
        }
    }

    private void poll() {
        Remote target = remote;
        if (target == null || commandPending || !foreground) {
            return;
        }
        polling = true;
        io.execute(() -> {
            try {
                JSONObject state = target.state();
                main.post(() -> finishPoll(target, state, null));
            } catch (Exception error) {
                main.post(() -> finishPoll(target, null, error));
            }
        });
    }

    private void finishPoll(Remote target, JSONObject state, Exception error) {
        polling = false;
        if (isDestroyed()) {
            return;
        }
        if (remote == target && foreground && !commandPending) {
            if (error == null) {
                renderState(state);
                online = true;
                String address = getString(R.string.connected, target.address());
                if (!address.contentEquals(connection.getText())) {
                    connection.setText(address);
                }
            } else {
                showConnectionError(error);
            }
            updateControls();
        }
        schedulePoll(1000);
    }

    private void showConnectionError(Exception error) {
        online = false;
        if (error instanceof Remote.HttpError) {
            int status = ((Remote.HttpError) error).status;
            if (status == 401) {
                forget(R.string.pair_again);
                return;
            }
            if (status == 503) {
                connection.setText(R.string.desktop_closed);
                return;
            }
        }
        connection.setText(error instanceof SSLException ? R.string.identity_changed : R.string.connection_lost);
    }

    private void send(String name, Map<String, ?> arguments) {
        Remote target = remote;
        if (target == null || !online || commandPending) {
            return;
        }
        commandPending = true;
        main.removeCallbacks(poll);
        updateControls();
        io.execute(() -> {
            Exception failure = null;
            try {
                target.command(name, arguments);
            } catch (Exception error) {
                failure = error;
            }
            Exception result = failure;
            main.post(() -> {
                commandPending = false;
                if (isDestroyed()) {
                    return;
                }
                online = false;
                if (result != null && remote == target && foreground) {
                    if (result instanceof Remote.HttpError && ((Remote.HttpError) result).status == 422) {
                        int error = name.equals("add") || name.equals("play-next")
                                ? R.string.queue_failed : R.string.command_failed;
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                    } else {
                        showConnectionError(result);
                        Toast.makeText(this, R.string.command_failed, Toast.LENGTH_LONG).show();
                    }
                }
                updateControls();
                schedulePoll(0);
            });
        });
    }

    private void renderState(JSONObject state) {
        JSONObject current = state.optJSONObject("current");
        JSONObject track = current == null ? null : current.optJSONObject("track");
        String status = current == null ? "" : current.optString("state");
        hasTrack = track != null;
        loading = status.equals("loading");
        playing = status.equals("playing");
        showProgress(current, hasTrack && (playing || status.equals("paused")));
        title.setText(hasTrack ? track.optString("title") : getString(R.string.no_track));
        artists.setText(artistNames(track));
        playback.setText(switch (status) {
            case "playing" -> R.string.playing;
            case "paused" -> R.string.paused;
            case "loading" -> R.string.loading;
            default -> R.string.idle;
        });
        play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        play.setContentDescription(getString(playing ? R.string.pause : R.string.play));

        JSONArray upcoming = state.optJSONArray("upcoming");
        JSONArray previous = state.optJSONArray("previous");
        boolean truncated = state.optBoolean("truncated");
        hasUpcoming = upcoming != null && upcoming.length() > 0;
        hasPrevious = previous != null && previous.length() > 0;
        String snapshot = String.valueOf(upcoming) + previous + truncated;
        if (snapshot.equals(shownQueue)) {
            return;
        }
        shownQueue = snapshot;
        queueItems.removeAllViews();
        addTracks(R.string.upcoming, upcoming);
        addTracks(R.string.previous, previous);
        if (queueItems.getChildCount() == 0) {
            queueItems.addView(text(getString(R.string.queue_empty), 15, SUBTLE, false));
        }
        if (truncated) {
            queueItems.addView(text(getString(R.string.queue_truncated), 14, SUBTLE, false));
        }
    }

    private void showProgress(JSONObject current, boolean playable) {
        int total = current == null ? 0 : Math.max(0, current.optInt("duration", 0));
        seekUid = playable && total > 0 && !current.isNull("uid") ? current.optString("uid") : null;
        if (dragUid != null && dragUid.equals(seekUid)) {
            return;
        }
        int position = current == null ? 0 : Math.max(0, current.optInt("position", 0));
        if (total > 0) {
            position = Math.min(position, total);
        }
        progress.setMax(total);
        progress.setProgress(total > 0 ? position : 0);
        elapsed.setText(DateUtils.formatElapsedTime(position));
        duration.setText(total > 0 ? DateUtils.formatElapsedTime(total) : "–:––");
    }

    private void seekTo(int seconds) {
        if (seekUid == null || !progress.isEnabled()) {
            return;
        }
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("uid", seekUid);
        arguments.put("position", seconds);
        send("seek", arguments);
    }

    private void addTracks(int label, JSONArray tracks) {
        if (tracks == null || tracks.length() == 0) {
            return;
        }
        TextView heading = text(getString(label), 14, ACCENT, true);
        heading.setPadding(0, dp(12), 0, dp(4));
        queueItems.addView(heading);
        for (int index = 0; index < tracks.length(); index++) {
            JSONObject track = tracks.optJSONObject(index);
            if (track != null) {
                LinearLayout row = new LinearLayout(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(48));
                row.setPadding(0, dp(10), 0, dp(10));
                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                info.addView(text(track.optString("title"), 16, TEXT, true));
                String performer = artistNames(track);
                if (!performer.isEmpty()) {
                    info.addView(text(performer, 14, SUBTLE, false));
                }
                row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
                String uid = track.isNull("uid") ? "" : track.optString("uid");
                if (!uid.isEmpty()) {
                    ImageView icon = new ImageView(this);
                    icon.setImageResource(R.drawable.ic_play);
                    icon.setColorFilter(ACCENT);
                    row.addView(icon, dp(24), dp(24));
                    row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFA48B),
                            null, new ColorDrawable(Color.WHITE)));
                    row.setOnClickListener(view -> send("select", Collections.singletonMap("uid", uid)));
                    row.setFocusable(true);
                }
                queueItems.addView(row);
            }
        }
    }

    private String artistNames(JSONObject track) {
        List<String> names = new ArrayList<>();
        JSONArray artists = track == null ? null : track.optJSONArray("artists");
        if (artists != null) {
            for (int index = 0; index < artists.length(); index++) {
                names.add(artists.optString(index));
            }
        }
        return TextUtils.join(", ", names);
    }

    private void updateControls() {
        boolean paired = remote != null;
        boolean canSend = online && !commandPending;
        pair.setText(paired ? R.string.forget : R.string.pair);
        pair.setContentDescription(getString(paired ? R.string.disconnect : R.string.pair));
        pair.setEnabled(!pairing && !commandPending);
        pairHelp.setVisibility(paired ? View.GONE : View.VISIBLE);
        player.setVisibility(paired ? View.VISIBLE : View.GONE);
        queue.setVisibility(paired ? View.VISIBLE : View.GONE);
        play.setEnabled(canSend && !loading && (hasTrack || hasUpcoming));
        previous.setEnabled(canSend && hasPrevious);
        next.setEnabled(canSend && hasUpcoming);
        progress.setEnabled(canSend && seekUid != null);
        if (!progress.isEnabled()) {
            dragUid = null;
        }
        for (int i = 0; i < queueItems.getChildCount(); i++) {
            View row = queueItems.getChildAt(i);
            if (row.isClickable()) {
                row.setEnabled(canSend);
                row.setAlpha(canSend ? 1f : 0.55f);
            }
        }
        add.setEnabled(canSend);
    }

    private void addDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(22), 0, dp(22), 0);
        EditText query = new EditText(this);
        query.setHint(R.string.query);
        query.setSingleLine(true);
        query.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
        form.addView(query);
        CheckBox local = new CheckBox(this);
        local.setText(R.string.local_library);
        form.addView(local);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.add_last)
                .setView(form)
                .setPositiveButton(R.string.add, null)
                .setNegativeButton(R.string.add_next, null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view ->
                    submitQuery(dialog, query, local, "add"));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view ->
                    submitQuery(dialog, query, local, "play-next"));
        });
        dialog.show();
    }

    private void submitQuery(AlertDialog dialog, EditText field, CheckBox local, String command) {
        String query = field.getText().toString().trim();
        if (query.isEmpty()) {
            field.setError(getString(R.string.query_required));
            return;
        }
        if (!online) {
            Toast.makeText(this, R.string.connection_lost, Toast.LENGTH_LONG).show();
            return;
        }
        dialog.dismiss();
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("query", query);
        arguments.put("local", local.isChecked());
        send(command, arguments);
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(16), dp(20), dp(28));
        scroll.addView(content);
        setContentView(scroll);

        TextView heading = text(getString(R.string.app_name), 25, TEXT, true);
        Drawable logo = getDrawable(R.mipmap.ic_launcher_round);
        logo.setBounds(0, 0, dp(40), dp(40));
        heading.setCompoundDrawablesRelative(logo, null, null, null);
        heading.setCompoundDrawablePadding(dp(8));
        heading.setGravity(Gravity.CENTER_VERTICAL);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            heading.setAccessibilityHeading(true);
        }
        pair = button(R.string.pair, false);
        content.addView(header(heading, pair));
        connection = text("", 14, SUBTLE, false);
        connection.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(connection);
        pairHelp = text(getString(R.string.pair_help), 16, SUBTLE, false);
        below(content, pairHelp, 14);
        pair.setOnClickListener(view -> {
            if (remote == null) {
                startScanner();
            } else {
                forget(R.string.unpaired);
            }
        });

        LinearLayout card = card();
        player = card;
        playback = text(getString(R.string.idle), 14, ACCENT, true);
        card.addView(playback);
        title = text(getString(R.string.no_track), 28, TEXT, true);
        below(card, title, 12);
        artists = text("", 16, SUBTLE, false);
        card.addView(artists);
        progress = new SeekBar(this);
        progress.setPadding(dp(8), 0, dp(8), 0);
        progress.setContentDescription(getString(R.string.seek));
        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                dragUid = seekUid;
            }

            @Override
            public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && (dragUid == null || dragUid.equals(seekUid))) {
                    elapsed.setText(DateUtils.formatElapsedTime(value));
                    if (dragUid == null && !bar.isPressed()) {
                        seekTo(value); // Keyboard and accessibility actions have no touch callbacks.
                    }
                }
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                if (dragUid != null && dragUid.equals(seekUid)) {
                    seekTo(bar.getProgress());
                }
                dragUid = null;
            }
        });
        card.addView(progress, -1, dp(48));
        LinearLayout times = new LinearLayout(this);
        elapsed = text("", 13, SUBTLE, false);
        duration = text("", 13, SUBTLE, false);
        times.addView(elapsed, new LinearLayout.LayoutParams(0, -2, 1));
        times.addView(duration);
        card.addView(times);
        showProgress(null, false);
        play = transport(R.drawable.ic_play, R.string.play, true);
        play.setOnClickListener(view -> send(playing ? "pause" : "play", Collections.emptyMap()));
        previous = transport(R.drawable.ic_skip, R.string.prev, false);
        previous.setScaleX(-1);
        previous.setOnClickListener(view -> send("previous", Collections.emptyMap()));
        next = transport(R.drawable.ic_skip, R.string.next, false);
        next.setOnClickListener(view -> send("next", Collections.emptyMap()));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        controls.addView(previous, dp(56), dp(56));
        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(dp(66), dp(66));
        center.setMargins(dp(16), 0, dp(16), 0);
        controls.addView(play, center);
        controls.addView(next, dp(56), dp(56));
        below(card, controls, 12);
        below(content, card, 16);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        queue = list;
        TextView listHeading = text(getString(R.string.queue), 22, TEXT, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            listHeading.setAccessibilityHeading(true);
        }
        add = button(R.string.add, true);
        add.setOnClickListener(view -> addDialog());
        list.addView(header(listHeading, add));
        queueItems = new LinearLayout(this);
        queueItems.setOrientation(LinearLayout.VERTICAL);
        list.addView(queueItems);
        below(content, list, 20);
    }

    private LinearLayout header(TextView label, Button action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(action);
        return row;
    }

    private ImageButton transport(int icon, int label, boolean primary) {
        ImageButton control = new ImageButton(this);
        control.setImageResource(icon);
        control.setContentDescription(getString(label));
        control.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int inset = dp(primary ? 14 : 11);
        control.setPadding(inset, inset, inset, inset);
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        control.setImageTintList(new ColorStateList(states,
                new int[]{0x66CABDB7, primary ? BACKGROUND : TEXT}));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(new ColorStateList(states,
                new int[]{primary ? SURFACE : Color.TRANSPARENT, primary ? ACCENT : Color.TRANSPARENT}));
        control.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), circle, null));
        return control;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.rgb(77, 52, 45), SURFACE});
        background.setCornerRadius(dp(20));
        card.setBackground(background);
        return card;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return view;
    }

    private Button button(int label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        button.setTextColor(new ColorStateList(states, new int[]{SUBTLE, primary ? BACKGROUND : TEXT}));
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(dp(24));
        pill.setColor(new ColorStateList(states, new int[]{SURFACE, primary ? ACCENT : SURFACE}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), pill, null));
        button.setPadding(dp(16), 0, dp(16), 0);
        return button;
    }

    private void below(LinearLayout parent, View view, int margin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(margin);
        parent.addView(view, layout);
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}
