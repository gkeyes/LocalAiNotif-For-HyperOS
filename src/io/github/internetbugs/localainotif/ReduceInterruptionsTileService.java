package io.github.internetbugs.localainotif;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Control Center Quick Settings tile for "减少干扰" (Reduce Interruptions).
 * Uses the custom monochrome "星芒叠层" vector icon and stays strictly synced
 * with system_server ZenMode and MainActivity via InferenceProvider IPC.
 */
public final class ReduceInterruptionsTileService extends TileService {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private volatile boolean active;
    private volatile boolean lockScreenOnly;
    private volatile boolean inferenceAvailable;
    private volatile boolean busy;
    private boolean receiverRegistered;
    private boolean stateKnown;
    private long stateRevision;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!ReduceInterruptions.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            stateKnown = true;
            stateRevision++;
            active = intent.getBooleanExtra(ReduceInterruptions.EXTRA_ACTIVE, false);
            lockScreenOnly = intent.getBooleanExtra(
                    ReduceInterruptions.EXTRA_LOCK_SCREEN_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY);
            renderTile();
        }
    };

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        refreshFromProvider();
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        if (!receiverRegistered) {
            registerReceiver(stateReceiver,
                    new IntentFilter(ReduceInterruptions.ACTION_STATE_CHANGED),
                    ReduceInterruptions.STATE_SENDER_PERMISSION,
                    null,
                    Context.RECEIVER_EXPORTED);
            receiverRegistered = true;
        }
        renderTile();
        refreshFromProvider();
    }

    @Override
    public void onStopListening() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(stateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            receiverRegistered = false;
        }
        stateKnown = false;
        stateRevision++;
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (busy || !stateKnown) return;
        long revision = ++stateRevision;
        boolean target = !active;
        busy = true;
        active = target;
        renderTile();
        executor.execute(() -> {
            Bundle input = new Bundle();
            input.putBoolean(Config.KEY_REDUCE_ENABLED, target);
            Bundle finalResult = HyperSettingsUi.callSetConfig(this, input);
            mainHandler.post(() -> {
                if (stateRevision != revision) {
                    busy = false;
                    return;
                }
                if (finalResult != null) {
                    applyConfig(finalResult);
                } else {
                    active = !target;
                    renderTile();
                }
                busy = false;
            });
        });
    }

    @Override
    public void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }

    private void refreshFromProvider() {
        long revision = stateRevision;
        executor.execute(() -> {
            Bundle cfg = null;
            try {
                cfg = getContentResolver().call(HyperSettingsUi.PROVIDER, "get_config", null, null);
            } catch (RuntimeException ignored) {
            }
            Bundle finalCfg = cfg;
            mainHandler.post(() -> {
                if (revision != stateRevision) {
                    if (finalCfg != null && stateKnown) {
                        inferenceAvailable = canAttemptInference(finalCfg);
                        renderTile();
                    }
                    return;
                }
                if (finalCfg != null) {
                    applyConfig(finalCfg);
                } else {
                    renderTile();
                }
            });
        });
    }

    private void applyConfig(Bundle cfg) {
        stateKnown = true;
        active = cfg.getBoolean(Config.KEY_REDUCE_ENABLED, Config.DEFAULT_REDUCE_ENABLED);
        lockScreenOnly = cfg.getBoolean(
                Config.KEY_REDUCE_LOCK_SCREEN_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY);
        inferenceAvailable = canAttemptInference(cfg);
        renderTile();
    }

    private static boolean canAttemptInference(Bundle config) {
        return config.getBoolean(Config.KEY_MODEL_READY)
                || config.getBoolean(MiMoProtocol.KEY_CAN_ENQUEUE)
                || config.getBoolean(OnlineApi.AVAILABLE);
    }

    private void renderTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setLabel("减少干扰");
        tile.setIcon(ReduceInterruptions.createTileIcon(this));
        tile.setState(!stateKnown ? Tile.STATE_UNAVAILABLE : active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (!stateKnown) {
            tile.setSubtitle("正在读取状态…");
        } else if (!inferenceAvailable) {
            tile.setSubtitle(active ? "AI 不可用，按系统勿扰规则" : "AI 推理不可用");
        } else if (active) {
            tile.setSubtitle(lockScreenOnly ? "仅锁屏生效" : "放行重要通知");
        } else {
            tile.setSubtitle("已关闭");
        }
        tile.updateTile();
    }
}
