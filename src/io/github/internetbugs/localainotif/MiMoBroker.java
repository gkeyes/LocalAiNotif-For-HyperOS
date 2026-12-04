package io.github.internetbugs.localainotif;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Persistent synchronous facade for the MiMo worker injected into Xiaomi AIService.
 *
 * <p>The caller enqueues one raw text-generation request and waits for a terminal SQLite row. The
 * AIService worker atomically claims pending work and owns it through a random renewable lease.
 * SQLite is the source of truth; in-process wait slots only reduce completion latency.</p>
 */
public final class MiMoBroker {
    private static final String TAG = "LocalAiNotif-MiMo";
    private static final String DB_NAME = "mimo_broker.db";
    private static final int DB_VERSION = 1;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_SYNCHRONOUS_WAITERS = 4;
    private static final long TERMINAL_RETENTION_MS = 10L * 60L * 1000L;
    private static final long WAIT_RECHECK_MS = 1_000L;
    private static final long WORKER_READY_WINDOW_MS = 15_000L;

    private static final String TABLE = "requests";
    private static final String COL_ID = "id";
    private static final String COL_HASH = "request_hash";
    private static final String COL_PROMPT = "prompt";
    private static final String COL_JSON = "request_json";
    private static final String COL_STATE = "state";
    private static final String COL_RESULT = "result";
    private static final String COL_ERROR = "error";
    private static final String COL_WORKER = "worker";
    private static final String COL_TOKEN = "lease_token";
    private static final String COL_LEASE_UNTIL = "lease_until";
    private static final String COL_DEADLINE = "deadline_at";
    private static final String COL_ATTEMPTS = "attempts";
    private static final String COL_CREATED = "created_at";
    private static final String COL_UPDATED = "updated_at";

    private final Context context;
    private final Store store;
    private final ConcurrentHashMap<String, WaitSlot> waiters = new ConcurrentHashMap<>();
    private final Semaphore synchronousWaiters = new Semaphore(MAX_SYNCHRONOUS_WAITERS, true);
    private volatile int aiServiceUid;
    private volatile long lastWorkerContactElapsedMs;
    private volatile boolean generationVerified;
    private String revision = UUID.randomUUID().toString();
    private boolean enabled;

    synchronized String configure(boolean useMiMo) {
        String previous = revision;
        revision = UUID.randomUUID().toString();
        enabled = useMiMo;
        lastWorkerContactElapsedMs = 0L;
        generationVerified = false;
        return previous;
    }

    boolean isGenerationVerified() {
        return isWorkerReady() && generationVerified;
    }

    public MiMoBroker(Context value) {
        if (value == null) throw new IllegalArgumentException("context == null");
        Context app = value.getApplicationContext();
        context = app != null ? app : value;
        store = new Store(context);
        // Open eagerly so InferenceProvider.onCreate fails early instead of on the first notification.
        store.getWritableDatabase();
        PerfBench.hit(PerfBench.OPEN);
        aiServiceUid = resolveAiServiceUid();
    }

    /** Returns whether {@code method} belongs to the private AIService worker protocol. */
    public boolean handles(String method) {
        return MiMoProtocol.isWorkerMethod(method);
    }

    /** True while the authenticated AIService worker has contacted the broker recently. */
    boolean isWorkerReady() {
        long last = lastWorkerContactElapsedMs;
        if (last <= 0L) return false;
        long now = SystemClock.elapsedRealtime();
        return now >= last && now - last <= WORKER_READY_WINDOW_MS;
    }

    /**
     * Dispatches one private worker call. InferenceProvider.call should route matching methods here
     * before its public inference switch. ACL enforcement remains inside this class.
     */
    public synchronized Bundle handleWorkerCall(String method, String arg, Bundle extras) {
        enforceAiServiceCaller();
        boolean claim = MiMoProtocol.METHOD_CLAIM.equals(method);
        if (!claim && !MiMoProtocol.leaseMatchesRevision(string(extras, MiMoProtocol.KEY_TOKEN), revision)) {
            // Settle only the old SQLite lease. Never publish its result or refresh current readiness.
            finishTrusted(false, "推理引擎已切换或重置", extras);
            Bundle reply = ok();
            reply.putBoolean(MiMoProtocol.KEY_FOUND, false);
            return reply;
        }
        if (!enabled && claim) {
            lastWorkerContactElapsedMs = 0L;
            generationVerified = false;
            Bundle reply = new Bundle();
            reply.putBoolean(MiMoProtocol.KEY_PAUSED, true);
            return reply;
        }
        if (!isWorkerReady()) generationVerified = false;
        lastWorkerContactElapsedMs = SystemClock.elapsedRealtime();
        if (MiMoProtocol.METHOD_CLAIM.equals(method)) return claimTrusted(arg, extras);
        if (MiMoProtocol.METHOD_RENEW.equals(method)) return renewTrusted(extras);
        boolean complete = MiMoProtocol.METHOD_COMPLETE.equals(method);
        if (complete || MiMoProtocol.METHOD_FAIL.equals(method)) {
            Bundle reply = finishTrusted(complete, arg, extras);
            if (reply.getBoolean(MiMoProtocol.KEY_FOUND)) generationVerified = complete;
            return reply;
        }
        if (MiMoProtocol.METHOD_RELEASE.equals(method)) return releaseTrusted(extras);
        return error("unknown MiMo worker method");
    }

    /**
     * Enqueues and synchronously waits for one raw model result.
     *
     * @param stableRequestId optional id generated outside a Binder retry loop. If the id already
     *                        exists, an identical request joins that row; a hash mismatch is rejected.
     */
    public Bundle enqueueAndAwait(String systemPrompt, String userPrompt, double temperature,
            int maxTokens, boolean enableThinking, long timeoutMs, String stableRequestId) {
        String validation = validateGeneration(systemPrompt, userPrompt, temperature, maxTokens);
        if (validation != null) return error(validation);
        if (!synchronousWaiters.tryAcquire()) {
            return retryableError("too many concurrent MiMo requests");
        }
        try {
        if (stableRequestId != null && !stableRequestId.isEmpty()
                && !MiMoProtocol.validId(stableRequestId)) {
            return error("invalid stable request id");
        }

        long waitMs = MiMoProtocol.clampWaitMs(timeoutMs);
        long now = System.currentTimeMillis();
        long deadline = safeAdd(now, waitMs);
        String id = stableRequestId == null || stableRequestId.isEmpty()
                ? UUID.randomUUID().toString() : stableRequestId;
        String requestJson;
        String requestHash;
        try {
            requestJson = new JSONObject()
                    .put("temperature", temperature)
                    .put("maxTokens", maxTokens)
                    .put("enableThinking", enableThinking)
                    .put("systemPrompt", systemPrompt)
                    .toString();
            if (requestJson.length() > MiMoProtocol.MAX_REQUEST_JSON_CHARS) {
                return error("request json too large");
            }
            requestHash = requestHash(systemPrompt, userPrompt, temperature,
                    maxTokens, enableThinking);
        } catch (JSONException | NoSuchAlgorithmException exception) {
            Log.e(TAG, "Cannot encode MiMo generation request", exception);
            return error("cannot encode request");
        }

        WaitSlot slot = acquireWaitSlot(id);
        try {
            SQLiteDatabase db = store.getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put(COL_ID, id);
            values.put(COL_HASH, requestHash);
            values.put(COL_PROMPT, userPrompt);
            values.put(COL_JSON, requestJson);
            values.put(COL_STATE, MiMoProtocol.STATE_PENDING);
            values.put(COL_LEASE_UNTIL, 0L);
            values.put(COL_DEADLINE, deadline);
            values.put(COL_ATTEMPTS, 0);
            values.put(COL_CREATED, now);
            values.put(COL_UPDATED, now);
            long inserted = db.insertWithOnConflict(TABLE, null, values,
                    SQLiteDatabase.CONFLICT_IGNORE);
            if (inserted < 0) {
                Job existing = readJob(db, id);
                if (existing == null) return error("request id collision");
                if (!requestHash.equals(existing.requestHash)) {
                    return error("stable request id reused with different request");
                }
                // Do not silently resurrect a terminal request: Binder retries must join its result.
                if (MiMoProtocol.isTerminalState(existing.state)) return resultBundle(existing);
            } else {
                slot.benchQueuedAtNs = SystemClock.elapsedRealtimeNanos();
                PerfBench.hit(PerfBench.ACCEPT);
                prune(db, now);
            }
            return await(id, slot, waitMs);
        } catch (RuntimeException exception) {
            Log.e(TAG, "MiMo enqueue/wait failed", exception);
            return retryableError("broker unavailable");
        } finally {
            releaseWaitSlot(id, slot);
        }
        } finally {
            synchronousWaiters.release();
        }
    }

    private Bundle await(String id, WaitSlot slot, long waitMs) {
        long elapsedDeadline = safeAdd(SystemClock.elapsedRealtime(), waitMs);
        long observed = slot.version();
        while (true) {
            Job job = readJob(store.getReadableDatabase(), id);
            if (job == null) return retryableError("request disappeared");
            if (MiMoProtocol.isTerminalState(job.state)) return resultBundle(job);

            long now = System.currentTimeMillis();
            long remaining = Math.min(elapsedDeadline - SystemClock.elapsedRealtime(),
                    job.deadlineAt - now);
            if (remaining <= 0L) {
                expireOne(id, now, MiMoProtocol.DEADLINE_ERROR);
                Job terminal = readJob(store.getReadableDatabase(), id);
                if (terminal != null && MiMoProtocol.isTerminalState(terminal.state)) {
                    return resultBundle(terminal);
                }
                Bundle out = retryableError("request wait timed out");
                out.putString(MiMoProtocol.KEY_ID, id);
                out.putString(MiMoProtocol.KEY_STATE, job.state);
                return out;
            }
            try {
                observed = slot.awaitChange(observed, Math.min(remaining, WAIT_RECHECK_MS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                Bundle out = retryableError("request wait interrupted");
                out.putString(MiMoProtocol.KEY_ID, id);
                out.putString(MiMoProtocol.KEY_STATE, job.state);
                return out;
            }
        }
    }

    private Bundle claimTrusted(String arg, Bundle extras) {
        String worker = extras == null ? null : extras.getString(MiMoProtocol.KEY_WORKER);
        if (worker == null || worker.trim().isEmpty()) worker = arg;
        if (worker == null || worker.trim().isEmpty()) worker = "ai-service";
        worker = worker.trim();
        if (worker.length() > 128) return error("worker name too large");
        String requestedId = extras == null ? null : extras.getString(MiMoProtocol.KEY_ID);
        if (requestedId != null && !requestedId.isEmpty() && !MiMoProtocol.validId(requestedId)) {
            return error("invalid request id");
        }
        long requestedLease = extras == null ? MiMoProtocol.DEFAULT_LEASE_MS
                : extras.getLong(MiMoProtocol.KEY_LEASE_MS, MiMoProtocol.DEFAULT_LEASE_MS);
        long leaseMs = MiMoProtocol.clampLeaseMs(requestedLease);
        long now = System.currentTimeMillis();
        SQLiteDatabase db = store.getWritableDatabase();
        Cursor cursor = null;
        db.beginTransaction();
        try {
            maintainLocked(db, now);
            String selection = COL_STATE + "=? AND " + COL_DEADLINE + ">? AND "
                    + COL_ATTEMPTS + "<?";
            String[] selectionArgs = new String[]{MiMoProtocol.STATE_PENDING,
                    Long.toString(now), Integer.toString(MAX_ATTEMPTS)};
            if (requestedId != null && !requestedId.isEmpty()) {
                selection += " AND " + COL_ID + "=?";
                selectionArgs = new String[]{MiMoProtocol.STATE_PENDING, Long.toString(now),
                        Integer.toString(MAX_ATTEMPTS), requestedId};
            }
            cursor = db.query(TABLE,
                    new String[]{COL_ID, COL_PROMPT, COL_JSON, COL_ATTEMPTS, COL_CREATED,
                            COL_DEADLINE},
                    selection, selectionArgs, null, null, COL_CREATED + " ASC", "1");
            if (!cursor.moveToFirst()) {
                PerfBench.hit(PerfBench.EMPTY);
                db.setTransactionSuccessful();
                Bundle out = ok();
                out.putBoolean(MiMoProtocol.KEY_FOUND, false);
                return out;
            }
            String id = cursor.getString(0);
            String prompt = cursor.getString(1);
            String json = cursor.isNull(2) ? null : cursor.getString(2);
            int attempts = cursor.getInt(3) + 1;
            long created = cursor.getLong(4);
            long hardDeadline = cursor.getLong(5);
            String token = revision + ":" + UUID.randomUUID();
            ContentValues running = new ContentValues();
            running.put(COL_STATE, MiMoProtocol.STATE_RUNNING);
            running.put(COL_WORKER, worker);
            running.put(COL_TOKEN, token);
            running.put(COL_LEASE_UNTIL, Math.min(safeAdd(now, leaseMs), hardDeadline));
            running.put(COL_ATTEMPTS, attempts);
            running.put(COL_UPDATED, now);
            int changed = db.update(TABLE, running, COL_ID + "=? AND " + COL_STATE + "=?",
                    new String[]{id, MiMoProtocol.STATE_PENDING});
            if (changed != 1) return error("claim race");
            db.setTransactionSuccessful();
            PerfBench.hit(PerfBench.CLAIM);
            WaitSlot benchSlot = waiters.get(id);
            if (attempts == 1) PerfBench.firstClaim(benchSlot != null ? benchSlot.benchQueuedAtNs : 0L);

            Bundle out = ok();
            out.putBoolean(MiMoProtocol.KEY_FOUND, true);
            out.putString(MiMoProtocol.KEY_ID, id);
            out.putString(MiMoProtocol.KEY_TOKEN, token);
            out.putString(MiMoProtocol.KEY_TEXT, prompt);
            out.putString(MiMoProtocol.KEY_JSON, json);
            out.putString(MiMoProtocol.KEY_STATE, MiMoProtocol.STATE_RUNNING);
            out.putString(MiMoProtocol.KEY_WORKER, worker);
            out.putInt(MiMoProtocol.KEY_ATTEMPTS, attempts);
            out.putLong(MiMoProtocol.KEY_CREATED_AT, created);
            out.putLong(MiMoProtocol.KEY_UPDATED_AT, now);
            out.putLong(MiMoProtocol.KEY_DEADLINE_AT, hardDeadline);
            return out;
        } catch (RuntimeException exception) {
            Log.e(TAG, "MiMo claim failed", exception);
            return error("broker unavailable");
        } finally {
            if (cursor != null) cursor.close();
            db.endTransaction();
        }
    }

    private Bundle renewTrusted(Bundle extras) {
        String id = string(extras, MiMoProtocol.KEY_ID);
        String token = string(extras, MiMoProtocol.KEY_TOKEN);
        if (!MiMoProtocol.validId(id) || !MiMoProtocol.validId(token)) {
            return error("missing lease");
        }
        long requested = extras == null ? MiMoProtocol.DEFAULT_LEASE_MS
                : extras.getLong(MiMoProtocol.KEY_LEASE_MS, MiMoProtocol.DEFAULT_LEASE_MS);
        long leaseMs = MiMoProtocol.clampLeaseMs(requested);
        long now = System.currentTimeMillis();
        SQLiteDatabase db = store.getWritableDatabase();
        maintain(db, now);

        long deadline = readDeadline(db, id, token);
        if (deadline <= now) {
            expireOne(id, now, MiMoProtocol.DEADLINE_ERROR);
            Bundle out = ok();
            out.putBoolean(MiMoProtocol.KEY_FOUND, false);
            return out;
        }
        ContentValues values = new ContentValues();
        values.put(COL_LEASE_UNTIL, Math.min(safeAdd(now, leaseMs), deadline));
        values.put(COL_UPDATED, now);
        int changed = db.update(TABLE, values,
                COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=? AND "
                        + COL_LEASE_UNTIL + ">? AND " + COL_DEADLINE + ">?",
                new String[]{id, MiMoProtocol.STATE_RUNNING, token,
                        Long.toString(now), Long.toString(now)});
        Bundle out = ok();
        out.putBoolean(MiMoProtocol.KEY_FOUND, changed == 1);
        return out;
    }

    private Bundle finishTrusted(boolean success, String arg, Bundle extras) {
        String id = string(extras, MiMoProtocol.KEY_ID);
        String token = string(extras, MiMoProtocol.KEY_TOKEN);
        String key = success ? MiMoProtocol.KEY_RESULT : MiMoProtocol.KEY_ERROR;
        String value = extras == null ? null : extras.getString(key);
        if (value == null) value = arg;
        if (!MiMoProtocol.validId(id) || !MiMoProtocol.validId(token)) {
            return error("missing lease");
        }
        if (value == null) value = "";
        if (value.length() > MiMoProtocol.MAX_RESULT_CHARS) return error("result too large");

        long now = System.currentTimeMillis();
        SQLiteDatabase db = store.getWritableDatabase();
        maintain(db, now);
        ContentValues values = new ContentValues();
        values.put(COL_STATE, success ? MiMoProtocol.STATE_DONE : MiMoProtocol.STATE_FAILED);
        scrubTerminalInput(values);
        if (success) {
            values.put(COL_RESULT, value);
            values.putNull(COL_ERROR);
        } else {
            values.put(COL_ERROR, value);
            values.putNull(COL_RESULT);
        }
        values.putNull(COL_TOKEN);
        values.put(COL_LEASE_UNTIL, 0L);
        values.put(COL_UPDATED, now);
        int changed = db.update(TABLE, values,
                COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=? AND "
                        + COL_DEADLINE + ">?",
                new String[]{id, MiMoProtocol.STATE_RUNNING, token, Long.toString(now)});
        Bundle out = ok();
        out.putBoolean(MiMoProtocol.KEY_FOUND, changed == 1);
        if (changed != 1) out.putString(MiMoProtocol.KEY_ERROR,
                "lease no longer owns request");
        if (changed == 1) signal(id);
        return out;
    }

    private Bundle releaseTrusted(Bundle extras) {
        String id = string(extras, MiMoProtocol.KEY_ID);
        String token = string(extras, MiMoProtocol.KEY_TOKEN);
        if (!MiMoProtocol.validId(id) || !MiMoProtocol.validId(token)) {
            return error("missing lease");
        }
        long now = System.currentTimeMillis();
        SQLiteDatabase db = store.getWritableDatabase();
        Cursor cursor = null;
        db.beginTransaction();
        boolean terminal = false;
        try {
            maintainLocked(db, now);
            cursor = db.query(TABLE, new String[]{COL_ATTEMPTS, COL_DEADLINE},
                    COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=?",
                    new String[]{id, MiMoProtocol.STATE_RUNNING, token},
                    null, null, null, "1");
            if (!cursor.moveToFirst()) {
                db.setTransactionSuccessful();
                Bundle out = ok();
                out.putBoolean(MiMoProtocol.KEY_FOUND, false);
                return out;
            }
            int attempts = cursor.getInt(0);
            long deadline = cursor.getLong(1);
            ContentValues values = new ContentValues();
            if (deadline <= now || attempts >= MAX_ATTEMPTS) {
                values.put(COL_STATE, MiMoProtocol.STATE_FAILED);
                scrubTerminalInput(values);
                values.put(COL_ERROR, deadline <= now
                        ? MiMoProtocol.DEADLINE_ERROR : "worker retry limit exceeded");
                values.putNull(COL_RESULT);
                terminal = true;
            } else {
                values.put(COL_STATE, MiMoProtocol.STATE_PENDING);
                values.putNull(COL_WORKER);
            }
            values.putNull(COL_TOKEN);
            values.put(COL_LEASE_UNTIL, 0L);
            values.put(COL_UPDATED, now);
            int changed = db.update(TABLE, values,
                    COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=?",
                    new String[]{id, MiMoProtocol.STATE_RUNNING, token});
            db.setTransactionSuccessful();
            Bundle out = ok();
            out.putBoolean(MiMoProtocol.KEY_FOUND, changed == 1);
            return out;
        } finally {
            if (cursor != null) cursor.close();
            db.endTransaction();
            if (terminal) signal(id);
        }
    }

    private void enforceAiServiceCaller() {
        int callingUid = Binder.getCallingUid();
        int expectedUid = aiServiceUid;
        if (expectedUid < 0 || expectedUid != callingUid) {
            expectedUid = resolveAiServiceUid();
            aiServiceUid = expectedUid;
        }
        if (callingUid < 0 || callingUid != expectedUid
                || !uidContainsPackage(callingUid, MiMoProtocol.AI_SERVICE_PACKAGE)) {
            throw new SecurityException("Caller is not Xiaomi AIService");
        }
    }

    private int resolveAiServiceUid() {
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(
                    MiMoProtocol.AI_SERVICE_PACKAGE, 0);
            return info.uid;
        } catch (PackageManager.NameNotFoundException | RuntimeException exception) {
            Log.w(TAG, "Xiaomi AIService UID is unavailable");
            return -1;
        }
    }

    private boolean uidContainsPackage(int uid, String expected) {
        try {
            String[] packages = context.getPackageManager().getPackagesForUid(uid);
            if (packages == null) return false;
            for (String name : packages) if (expected.equals(name)) return true;
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private void maintain(SQLiteDatabase db, long now) {
        db.beginTransaction();
        try {
            maintainLocked(db, now);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Must run inside the caller's write transaction. */
    private void maintainLocked(SQLiteDatabase db, long now) {
        ContentValues deadlineFailed = new ContentValues();
        deadlineFailed.put(COL_STATE, MiMoProtocol.STATE_FAILED);
        scrubTerminalInput(deadlineFailed);
        deadlineFailed.put(COL_ERROR, MiMoProtocol.DEADLINE_ERROR);
        deadlineFailed.putNull(COL_RESULT);
        deadlineFailed.putNull(COL_TOKEN);
        deadlineFailed.put(COL_LEASE_UNTIL, 0L);
        deadlineFailed.put(COL_UPDATED, now);
        db.update(TABLE, deadlineFailed,
                COL_STATE + " IN (?,?) AND " + COL_DEADLINE + "<=?",
                new String[]{MiMoProtocol.STATE_PENDING, MiMoProtocol.STATE_RUNNING,
                        Long.toString(now)});

        ContentValues exhausted = new ContentValues();
        exhausted.put(COL_STATE, MiMoProtocol.STATE_FAILED);
        scrubTerminalInput(exhausted);
        exhausted.put(COL_ERROR, "worker retry limit exceeded");
        exhausted.putNull(COL_RESULT);
        exhausted.putNull(COL_TOKEN);
        exhausted.put(COL_LEASE_UNTIL, 0L);
        exhausted.put(COL_UPDATED, now);
        db.update(TABLE, exhausted,
                COL_STATE + "=? AND " + COL_LEASE_UNTIL + ">0 AND "
                        + COL_LEASE_UNTIL + "<=? AND " + COL_ATTEMPTS + ">=?",
                new String[]{MiMoProtocol.STATE_RUNNING, Long.toString(now),
                        Integer.toString(MAX_ATTEMPTS)});

        ContentValues pending = new ContentValues();
        pending.put(COL_STATE, MiMoProtocol.STATE_PENDING);
        pending.putNull(COL_WORKER);
        pending.putNull(COL_TOKEN);
        pending.put(COL_LEASE_UNTIL, 0L);
        pending.put(COL_UPDATED, now);
        db.update(TABLE, pending,
                COL_STATE + "=? AND " + COL_LEASE_UNTIL + ">0 AND "
                        + COL_LEASE_UNTIL + "<=? AND " + COL_ATTEMPTS + "<?",
                new String[]{MiMoProtocol.STATE_RUNNING, Long.toString(now),
                        Integer.toString(MAX_ATTEMPTS)});

        prune(db, now);
    }

    private void expireOne(String id, long now, String reason) {
        ContentValues values = new ContentValues();
        values.put(COL_STATE, MiMoProtocol.STATE_FAILED);
        scrubTerminalInput(values);
        values.put(COL_ERROR, reason);
        values.putNull(COL_RESULT);
        values.putNull(COL_TOKEN);
        values.put(COL_LEASE_UNTIL, 0L);
        values.put(COL_UPDATED, now);
        int changed = store.getWritableDatabase().update(TABLE, values,
                COL_ID + "=? AND " + COL_STATE + " IN (?,?) AND " + COL_DEADLINE + "<=?",
                new String[]{id, MiMoProtocol.STATE_PENDING, MiMoProtocol.STATE_RUNNING,
                        Long.toString(now)});
        if (changed == 1) signal(id);
    }

    private static void scrubTerminalInput(ContentValues values) {
        values.put(COL_PROMPT, "");
        values.put(COL_JSON, "");
    }

    private static void prune(SQLiteDatabase db, long now) {
        db.delete(TABLE, COL_STATE + " IN (?,?) AND " + COL_UPDATED + "<?",
                new String[]{MiMoProtocol.STATE_DONE, MiMoProtocol.STATE_FAILED,
                        Long.toString(now - TERMINAL_RETENTION_MS)});
    }

    private static long readDeadline(SQLiteDatabase db, String id, String token) {
        Cursor cursor = db.query(TABLE, new String[]{COL_DEADLINE},
                COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=?",
                new String[]{id, MiMoProtocol.STATE_RUNNING, token},
                null, null, null, "1");
        try {
            return cursor.moveToFirst() ? cursor.getLong(0) : -1L;
        } finally {
            cursor.close();
        }
    }

    private static Job readJob(SQLiteDatabase db, String id) {
        Cursor cursor = db.query(TABLE,
                new String[]{COL_HASH, COL_STATE, COL_RESULT, COL_ERROR, COL_WORKER,
                        COL_ATTEMPTS, COL_CREATED, COL_UPDATED, COL_DEADLINE},
                COL_ID + "=?", new String[]{id}, null, null, null, "1");
        try {
            if (!cursor.moveToFirst()) return null;
            return new Job(id, cursor.getString(0), cursor.getString(1),
                    cursor.isNull(2) ? null : cursor.getString(2),
                    cursor.isNull(3) ? null : cursor.getString(3),
                    cursor.isNull(4) ? null : cursor.getString(4),
                    cursor.getInt(5), cursor.getLong(6), cursor.getLong(7), cursor.getLong(8));
        } finally {
            cursor.close();
        }
    }

    private static Bundle resultBundle(Job job) {
        Bundle out = new Bundle();
        out.putBoolean(MiMoProtocol.KEY_OK, MiMoProtocol.STATE_DONE.equals(job.state));
        out.putBoolean(MiMoProtocol.KEY_FOUND, true);
        out.putString(MiMoProtocol.KEY_ID, job.id);
        out.putString(MiMoProtocol.KEY_STATE, job.state);
        if (job.result != null) out.putString(MiMoProtocol.KEY_RESULT, job.result);
        if (MiMoProtocol.isDeadlineFailure(job.error)) out.putBoolean(MiMoProtocol.STATUS_RETRY, true);
        if (job.error != null) out.putString(MiMoProtocol.KEY_ERROR, job.error);
        if (job.worker != null) out.putString(MiMoProtocol.KEY_WORKER, job.worker);
        out.putInt(MiMoProtocol.KEY_ATTEMPTS, job.attempts);
        out.putLong(MiMoProtocol.KEY_CREATED_AT, job.createdAt);
        out.putLong(MiMoProtocol.KEY_UPDATED_AT, job.updatedAt);
        out.putLong(MiMoProtocol.KEY_DEADLINE_AT, job.deadlineAt);
        return out;
    }

    private WaitSlot acquireWaitSlot(String id) {
        return waiters.compute(id, (key, current) -> {
            WaitSlot slot = current == null ? new WaitSlot() : current;
            slot.references++;
            return slot;
        });
    }

    private void releaseWaitSlot(String id, WaitSlot slot) {
        waiters.computeIfPresent(id, (key, current) -> {
            if (current != slot) return current;
            current.references--;
            return current.references <= 0 ? null : current;
        });
    }

    private void signal(String id) {
        WaitSlot slot = waiters.get(id);
        if (slot != null) slot.signal();
    }

    private static String validateGeneration(String systemPrompt, String userPrompt,
            double temperature, int maxTokens) {
        if (systemPrompt == null || systemPrompt.length() > MiMoProtocol.MAX_SYSTEM_PROMPT_CHARS) {
            return "invalid system prompt";
        }
        if (userPrompt == null || userPrompt.trim().isEmpty()
                || userPrompt.length() > MiMoProtocol.MAX_USER_PROMPT_CHARS) {
            return "invalid user prompt";
        }
        if (Double.isNaN(temperature) || Double.isInfinite(temperature)
                || temperature < 0.0d || temperature > 1.0d) {
            return "invalid temperature";
        }
        if (maxTokens < MiMoProtocol.MIN_MAX_TOKENS
                || maxTokens > MiMoProtocol.MAX_MAX_TOKENS) {
            return "invalid maxTokens";
        }
        return null;
    }

    private static String requestHash(String systemPrompt, String userPrompt, double temperature,
            int maxTokens, boolean enableThinking)
            throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        updateHash(digest, systemPrompt);
        updateHash(digest, userPrompt);
        updateHash(digest, Double.toString(temperature));
        updateHash(digest, Integer.toString(maxTokens));
        updateHash(digest, Boolean.toString(enableThinking));
        byte[] bytes = digest.digest();
        char[] hex = new char[bytes.length * 2];
        final char[] alphabet = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            hex[i * 2] = alphabet[value >>> 4];
            hex[i * 2 + 1] = alphabet[value & 0x0f];
        }
        return new String(hex);
    }

    private static void updateHash(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        if (right < 0L && left < Long.MIN_VALUE - right) return Long.MIN_VALUE;
        return left + right;
    }

    private static String string(Bundle extras, String key) {
        return extras == null ? null : extras.getString(key);
    }

    private static Bundle ok() {
        Bundle out = new Bundle();
        out.putBoolean(MiMoProtocol.KEY_OK, true);
        return out;
    }

    private static Bundle retryableError(String message) {
        Bundle reply = error(message);
        reply.putBoolean(MiMoProtocol.STATUS_RETRY, true);
        return reply;
    }

    private static Bundle error(String message) {
        Bundle out = new Bundle();
        out.putBoolean(MiMoProtocol.KEY_OK, false);
        out.putString(MiMoProtocol.KEY_ERROR, message);
        return out;
    }

    private static final class Job {
        final String id;
        final String requestHash;
        final String state;
        final String result;
        final String error;
        final String worker;
        final int attempts;
        final long createdAt;
        final long updatedAt;
        final long deadlineAt;

        Job(String id, String requestHash, String state, String result, String error,
                String worker, int attempts, long createdAt, long updatedAt, long deadlineAt) {
            this.id = id;
            this.requestHash = requestHash;
            this.state = state;
            this.result = result;
            this.error = error;
            this.worker = worker;
            this.attempts = attempts;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.deadlineAt = deadlineAt;
        }
    }

    private static final class WaitSlot {
        int references;
        volatile long benchQueuedAtNs; // in-process; lost/stale stamps are not counted as latency samples
        private long generation;

        synchronized long version() {
            return generation;
        }

        synchronized long awaitChange(long observed, long timeoutMs) throws InterruptedException {
            if (generation == observed && timeoutMs > 0L) wait(timeoutMs);
            return generation;
        }

        synchronized void signal() {
            generation++;
            notifyAll();
        }
    }

    private static final class Store extends SQLiteOpenHelper {
        Store(Context context) {
            super(context, DB_NAME, null, DB_VERSION);
            setWriteAheadLoggingEnabled(true);
        }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " ("
                    + COL_ID + " TEXT PRIMARY KEY,"
                    + COL_HASH + " TEXT NOT NULL,"
                    + COL_PROMPT + " TEXT NOT NULL,"
                    + COL_JSON + " TEXT NOT NULL,"
                    + COL_STATE + " TEXT NOT NULL,"
                    + COL_RESULT + " TEXT,"
                    + COL_ERROR + " TEXT,"
                    + COL_WORKER + " TEXT,"
                    + COL_TOKEN + " TEXT,"
                    + COL_LEASE_UNTIL + " INTEGER NOT NULL DEFAULT 0,"
                    + COL_DEADLINE + " INTEGER NOT NULL,"
                    + COL_ATTEMPTS + " INTEGER NOT NULL DEFAULT 0,"
                    + COL_CREATED + " INTEGER NOT NULL,"
                    + COL_UPDATED + " INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX requests_state_created ON " + TABLE
                    + "(" + COL_STATE + "," + COL_CREATED + ")");
            db.execSQL("CREATE INDEX requests_deadline ON " + TABLE
                    + "(" + COL_DEADLINE + ")");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            throw new IllegalStateException("Unsupported MiMo broker database upgrade "
                    + oldVersion + " -> " + newVersion);
        }
    }
}
