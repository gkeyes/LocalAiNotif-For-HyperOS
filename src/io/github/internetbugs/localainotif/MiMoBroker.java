package io.github.internetbugs.localainotif;

import android.app.BroadcastOptions;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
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
    private static final String RESET_ERROR = "推理引擎已切换或重置";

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
    private static final String LEASE_OWNER_SELECTION = "id=? AND state=? AND lease_token=?";
    // Null (including terminal/deadline-limited/exhausted rows) means no more scheduled claims.
    private static final String NEXT_RETRY_LEASE_SQL = "SELECT MIN(lease_until) FROM requests"
            + " WHERE state=? AND lease_until>? AND lease_until<deadline_at AND attempts<?";

    private final Context context;
    private final Store store;
    // This broker is the database's sole creator. Cache the one cold existence check;
    // the first producer flips false to true under the same lock as claim.
    private Boolean queueExists;
    private final ConcurrentHashMap<String, WaitSlot> waiters = new ConcurrentHashMap<>();
    private final Semaphore synchronousWaiters = new Semaphore(MAX_SYNCHRONOUS_WAITERS, true);
    private final Runnable wakeWorker;
    private final Runnable workerDied;
    private final MiMoDoorbell.Link<Registration> link = new MiMoDoorbell.Link<>();
    private final MiMoDoorbell.Hints hints = new MiMoDoorbell.Hints();
    private int aiServiceUid = -1;
    private String revision = UUID.randomUUID().toString();
    private boolean configured;
    private boolean enabled;

    synchronized String configure(boolean useMiMo) {
        String previous = revision;
        boolean reset = configured;
        configured = true;
        revision = UUID.randomUUID().toString();
        enabled = false; // fail closed if the reset cannot be committed
        unlinkWorker();
        hints.acknowledged();
        if (reset && hasQueue()) {
            // No old pending job or late terminal result may cross a backend switch/reset.
            ContentValues failed = failedValues(RESET_ERROR, System.currentTimeMillis());
            store.getWritableDatabase().update(TABLE, failed, COL_STATE + " IN (?,?)",
                    new String[]{MiMoProtocol.STATE_RUNNING, MiMoProtocol.STATE_PENDING});
            for (WaitSlot slot : waiters.values()) slot.signal();
        }
        enabled = useMiMo;
        return previous;
    }

    synchronized boolean isGenerationVerified() {
        return isWorkerReady() && link.verified();
    }

    public MiMoBroker(Context value) { this(value, () -> {}, () -> {}); }

    MiMoBroker(Context value, Runnable wakeWorker, Runnable workerDied) {
        if (value == null) throw new IllegalArgumentException("context == null");
        Context app = value.getApplicationContext();
        context = app != null ? app : value;
        this.wakeWorker = wakeWorker;
        this.workerDied = workerDied;
        store = new Store(context); // SQLiteOpenHelper stays unopened until queue work.
    }

    /** Called under the broker lock. An empty host probe need not create a database. */
    private boolean hasQueue() {
        if (queueExists == null) queueExists = context.getDatabasePath(DB_NAME).isFile();
        return queueExists;
    }

    /** Returns whether {@code method} belongs to the private AIService worker protocol. */
    public boolean handles(String method) {
        return MiMoProtocol.isWorkerMethod(method);
    }

    /** A live authenticated process, not a claim timestamp or a promise of model success. */
    synchronized boolean isWorkerReady() {
        Registration worker = link.current();
        return enabled && worker != null && worker.binder.isBinderAlive();
    }

    private final class Registration implements IBinder.DeathRecipient {
        final IBinder binder;
        Bundle lease; // id + ownership token only, never the claim's text or JSON

        Registration(IBinder binder) { this.binder = binder; }

        @Override public void binderDied() {
            synchronized (MiMoBroker.this) {
                if (!link.forget(this)) return;
                // A confirmed death can release this exact lease immediately. Also cover death
                // after complete but before the final probe, even if a producer stopped waiting.
                hints.acknowledged();
                try {
                    if (lease != null) releaseTrusted(lease);
                    hintPendingAfterDeath();
                } catch (RuntimeException unavailable) {
                    Log.w(TAG, "Could not recover dead worker; normal lease/deadline still apply");
                }
            }
            workerDied.run();
        }
    }

    private boolean registerTrusted(IBinder binder) {
        if (binder == null) return false;
        Registration current = link.current();
        if (current != null && current.binder == binder) return binder.isBinderAlive();
        Registration next = new Registration(binder);
        try {
            binder.linkToDeath(next, 0);
        } catch (RemoteException dead) {
            return false;
        }
        // link before publication, under the same lock as binderDied. A late old death is inert.
        unlinkWorker();
        link.replace(next);
        return true;
    }

    private void unlinkWorker() {
        Registration worker = link.current();
        if (link.forget(worker)) worker.binder.unlinkToDeath(worker, 0);
    }

    /**
     * Dispatches one private worker call. InferenceProvider.call should route matching methods here
     * before its public inference switch. ACL enforcement remains inside this class.
     */
    public synchronized Bundle handleWorkerCall(String method, String arg, Bundle extras) {
        enforceAiServiceCaller();
        boolean hello = MiMoProtocol.METHOD_HELLO.equals(method);
        if (hello || MiMoProtocol.METHOD_CLAIM.equals(method)) {
            if (!enabled) {
                Bundle reply = ok();
                reply.putBoolean(MiMoProtocol.KEY_PAUSED, true);
                return reply;
            }
            IBinder binder = extras == null ? null : extras.getBinder(MiMoProtocol.KEY_WORKER_BINDER);
            if ((hello || binder != null) && !registerTrusted(binder)) return error("no live worker binder");
            if (hello) return ok(); // the receiver is already installed; worker claims immediately
            Bundle claim = claimTrusted(arg, extras);
            if (binder != null && claim.getBoolean(MiMoProtocol.KEY_OK)) {
                hints.acknowledged();
                Registration owner = link.current();
                if (claim.getBoolean(MiMoProtocol.KEY_FOUND)) {
                    Bundle lease = new Bundle(3);
                    lease.putString(MiMoProtocol.KEY_ID, claim.getString(MiMoProtocol.KEY_ID));
                    lease.putString(MiMoProtocol.KEY_TOKEN, claim.getString(MiMoProtocol.KEY_TOKEN));
                    lease.putLong(MiMoProtocol.KEY_LEASE_UNTIL, claim.getLong(MiMoProtocol.KEY_LEASE_UNTIL));
                    owner.lease = lease;
                } else {
                    owner.lease = null;
                }
            }
            return claim; // an older authenticated worker can still claim without a binder
        }
        if (!hasQueue()) return notFound();
        String token = string(extras, MiMoProtocol.KEY_TOKEN);
        if (!MiMoProtocol.leaseMatchesRevision(token, revision)) {
            // A restarted provider has a fresh revision but the persisted stable ID still belongs
            // to its waiter. Requeue only the exact unexpired old lease, never accept its output.
            // Explicit resets have already terminalized old rows, so release cannot revive them.
            if (enabled) hintRequeued(releaseTrusted(extras));
            else finishTrusted(false, RESET_ERROR, extras);
            return notFound();
        }
        Registration owner = link.current();
        boolean owns = owner != null && token.equals(string(owner.lease, MiMoProtocol.KEY_TOKEN));
        if (MiMoProtocol.METHOD_RENEW.equals(method)) {
            Bundle reply = renewTrusted(extras);
            if (owns && reply.getBoolean(MiMoProtocol.KEY_OK)) {
                if (reply.getBoolean(MiMoProtocol.KEY_FOUND)) owner.lease.putLong(
                        MiMoProtocol.KEY_LEASE_UNTIL, reply.getLong(MiMoProtocol.KEY_LEASE_UNTIL));
                else owner.lease = null;
            }
            return reply;
        }
        boolean complete = MiMoProtocol.METHOD_COMPLETE.equals(method);
        boolean release = MiMoProtocol.METHOD_RELEASE.equals(method);
        if (!release && !complete && !MiMoProtocol.METHOD_FAIL.equals(method)) return error("unknown MiMo worker method");
        Bundle reply = release ? releaseTrusted(extras) : finishTrusted(complete, arg, extras);
        if (owns && reply.getBoolean(MiMoProtocol.KEY_OK)) {
            owner.lease = null;
            if (!release && reply.getBoolean(MiMoProtocol.KEY_FOUND)) link.result(owner, complete);
        }
        if (release) hintRequeued(reply);
        return reply;
    }

    /**
     * Render all module-owned instructions inside :inference using this request's immutable snapshot.
     * Even an already-injected main-branch worker forwards empty-system messages without rewrapping.
     */
    Bundle enqueueAndAwait(String systemPrompt, String userPrompt, double temperature, int maxTokens,
            boolean enableThinking, long timeoutMs, String stableRequestId, String taskKind,
            LivePrompts.Snapshot snapshot) {
        if (snapshot == null) return error("missing prompt snapshot");
        String invalid = validateGeneration(systemPrompt, userPrompt, temperature, maxTokens);
        if (invalid != null) return error(invalid);
        if (stableRequestId != null && !stableRequestId.isEmpty() && !MiMoProtocol.validId(stableRequestId)) {
            return error("invalid stable request id");
        }
        String finalUser;
        try {
            finalUser = MiMoPromptDefaults.render(snapshot, taskKind, systemPrompt, userPrompt);
        } catch (IllegalArgumentException invalidTemplate) {
            return error("invalid MiMo prompt"); // never log template text, notification data or exception details
        }
        // Preserve both the original input limits above and the final wire limit below. Error, never clip.
        String id = liveRowId(stableRequestId, snapshot.revision);
        return enqueueAndAwait(MiMoProtocol.LIVE_WIRE_SYSTEM, finalUser, temperature, maxTokens,
                enableThinking, timeoutMs, id);
    }

    /** A retry in the same revision joins its row; a save/reset cannot see an older pending/terminal row. */
    static String liveRowId(String stableId, long promptRevision) {
        if (stableId == null || stableId.isEmpty()) stableId = UUID.randomUUID().toString();
        // The suffix is fixed-width even for a maximum-length caller ID. Never derive it from content.
        return MiMoProtocol.LIVE_ROW_PREFIX + Long.toString(promptRevision, 36) + ":"
                + UUID.nameUUIDFromBytes(stableId.getBytes(StandardCharsets.UTF_8));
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
            Log.e(TAG, "Cannot encode MiMo generation request: " + exception.getClass().getSimpleName());
            return error("cannot encode request");
        }

        WaitSlot slot = acquireWaitSlot(id);
        try {
            Bundle existing = insertOrJoin(id, requestHash, requestJson, userPrompt, now, deadline);
            return existing != null ? existing : await(id, slot, waitMs);
        } catch (RuntimeException exception) {
            Log.e(TAG, "MiMo enqueue/wait failed: " + exception.getClass().getSimpleName());
            return retryableError("broker unavailable");
        } finally {
            releaseWaitSlot(id, slot);
        }
        } finally {
            synchronousWaiters.release();
        }
    }

    /** Serialize commit + hint with claim/reset, but never hold the broker lock while waiting. */
    private synchronized Bundle insertOrJoin(String id, String hash, String json, String prompt,
            long now, long deadline) {
        if (!enabled) return error(RESET_ERROR);
        SQLiteDatabase db = store.getWritableDatabase();
        queueExists = true;
        ContentValues values = new ContentValues();
        values.put(COL_ID, id);
        values.put(COL_HASH, hash);
        values.put(COL_PROMPT, prompt);
        values.put(COL_JSON, json);
        values.put(COL_STATE, MiMoProtocol.STATE_PENDING);
        values.put(COL_LEASE_UNTIL, 0L);
        values.put(COL_DEADLINE, deadline);
        values.put(COL_ATTEMPTS, 0);
        values.put(COL_CREATED, now);
        values.put(COL_UPDATED, now);
        if (db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE) < 0) {
            Job existing = readJob(db, id);
            if (existing == null) return error("request id collision");
            if (!hash.equals(existing.requestHash)) return error("stable request id reused with different request");
            // Join (never resurrect) the existing row. Its waiter also covers a missed hint.
            return MiMoProtocol.isTerminalState(existing.state) ? resultBundle(existing) : null;
        }
        // insertWithOnConflict above is an autocommit, not an uncommitted SQLite transaction.
        hintCommittedWork(deadline);
        prune(db, now);
        return null;
    }

    /** Only invoked for a committed pending row. A hint is lossy and carries no request data. */
    private synchronized void hintCommittedWork(long deadline) {
        Registration live = isWorkerReady() ? link.current() : null;
        long leaseUntil = live == null || live.lease == null ? 0L : live.lease.getLong(MiMoProtocol.KEY_LEASE_UNTIL);
        if (!enabled || !hints.due(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deadline, leaseUntil)) return;
        long identity = Binder.clearCallingIdentity();
        try {
            try {
                BroadcastOptions options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true);
                context.sendBroadcast(new Intent(MiMoProtocol.ACTION_WORK_AVAILABLE)
                        .setPackage(MiMoProtocol.AI_SERVICE_PACKAGE).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY),
                        null, options.toBundle());
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Could not deliver MiMo work hint");
            }
            if (live == null) wakeWorker.run(); // bounded cold start; hello probes after registration
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Could not wake MiMo host for queued work");
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private synchronized Job observeActive(String id, long elapsedDeadline) {
        SQLiteDatabase db = store.getReadableDatabase();
        Job job = readJob(db, id);
        long now = System.currentTimeMillis();
        if (enabled && job != null && MiMoProtocol.STATE_RUNNING.equals(job.state)
                && job.leaseUntil <= now && job.deadlineAt > now) {
            maintain(db, now); // e.g. claim reply lost, or provider restarted before binderDied
            job = readJob(db, id);
        }
        if (enabled && job != null && MiMoProtocol.STATE_PENDING.equals(job.state)
                && SystemClock.elapsedRealtime() < elapsedDeadline) hintCommittedWork(job.deadlineAt);
        return job;
    }

    private Bundle await(String id, WaitSlot slot, long waitMs) {
        long elapsedDeadline = safeAdd(SystemClock.elapsedRealtime(), waitMs);
        long observed = slot.version();
        while (true) {
            Job job = observeActive(id, elapsedDeadline);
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
        if (!hasQueue()) return notFound();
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
                Bundle out = ok();
                out.putBoolean(MiMoProtocol.KEY_FOUND, false);
                // A replacement host can arrive before an orphan's lease expires. Give it one
                // precise wake-up only if there is an actual live row that could be retried.
                if (requestedId == null || requestedId.isEmpty()) {
                    try (Cursor next = db.rawQuery(NEXT_RETRY_LEASE_SQL, new String[]{
                            MiMoProtocol.STATE_RUNNING, Long.toString(now), Integer.toString(MAX_ATTEMPTS)})) {
                        if (next.moveToFirst() && !next.isNull(0)) out.putLong(MiMoProtocol.KEY_NEXT_LEASE_AT, next.getLong(0));
                    }
                }
                db.setTransactionSuccessful();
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
            long leaseUntil = Math.min(safeAdd(now, leaseMs), hardDeadline);
            running.put(COL_LEASE_UNTIL, leaseUntil);
            running.put(COL_ATTEMPTS, attempts);
            running.put(COL_UPDATED, now);
            int changed = db.update(TABLE, running, COL_ID + "=? AND " + COL_STATE + "=?",
                    new String[]{id, MiMoProtocol.STATE_PENDING});
            if (changed != 1) return error("claim race");
            db.setTransactionSuccessful();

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
            out.putLong(MiMoProtocol.KEY_LEASE_UNTIL, leaseUntil);
            return out;
        } catch (RuntimeException exception) {
            Log.e(TAG, "MiMo claim failed: " + exception.getClass().getSimpleName());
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
        long leaseUntil = Math.min(safeAdd(now, leaseMs), deadline);
        values.put(COL_LEASE_UNTIL, leaseUntil);
        values.put(COL_UPDATED, now);
        int changed = db.update(TABLE, values,
                COL_ID + "=? AND " + COL_STATE + "=? AND " + COL_TOKEN + "=? AND "
                        + COL_LEASE_UNTIL + ">? AND " + COL_DEADLINE + ">?",
                new String[]{id, MiMoProtocol.STATE_RUNNING, token,
                        Long.toString(now), Long.toString(now)});
        Bundle out = ok();
        out.putBoolean(MiMoProtocol.KEY_FOUND, changed == 1);
        if (changed == 1) out.putLong(MiMoProtocol.KEY_LEASE_UNTIL, leaseUntil);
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
                    LEASE_OWNER_SELECTION,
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
                    LEASE_OWNER_SELECTION,
                    new String[]{id, MiMoProtocol.STATE_RUNNING, token});
            db.setTransactionSuccessful();
            Bundle out = ok();
            out.putBoolean(MiMoProtocol.KEY_FOUND, changed == 1);
            if (changed == 1 && !terminal) out.putLong(MiMoProtocol.KEY_DEADLINE_AT, deadline);
            return out;
        } finally {
            if (cursor != null) cursor.close();
            db.endTransaction(); // release is visible before the caller can send a hint
            if (terminal) signal(id);
        }
    }

    private void hintRequeued(Bundle release) {
        long deadline = release.getLong(MiMoProtocol.KEY_DEADLINE_AT);
        if (deadline > 0) hintCommittedWork(deadline);
    }

    private void hintPendingAfterDeath() {
        if (!enabled || !hasQueue()) return;
        long now = System.currentTimeMillis();
        try (Cursor row = store.getReadableDatabase().query(TABLE, new String[]{COL_DEADLINE},
                COL_STATE + "=? AND " + COL_DEADLINE + ">? AND " + COL_ATTEMPTS + "<?",
                new String[]{MiMoProtocol.STATE_PENDING, Long.toString(now), Integer.toString(MAX_ATTEMPTS)},
                null, null, null, "1")) {
            if (row.moveToFirst()) hintCommittedWork(row.getLong(0));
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
        ContentValues deadlineFailed = failedValues(MiMoProtocol.DEADLINE_ERROR, now);
        db.update(TABLE, deadlineFailed,
                COL_STATE + " IN (?,?) AND " + COL_DEADLINE + "<=?",
                new String[]{MiMoProtocol.STATE_PENDING, MiMoProtocol.STATE_RUNNING,
                        Long.toString(now)});

        ContentValues exhausted = failedValues("worker retry limit exceeded", now);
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

    private static ContentValues failedValues(String reason, long now) {
        ContentValues values = new ContentValues();
        values.put(COL_STATE, MiMoProtocol.STATE_FAILED);
        scrubTerminalInput(values);
        values.put(COL_ERROR, reason);
        values.putNull(COL_RESULT);
        values.putNull(COL_TOKEN);
        values.put(COL_LEASE_UNTIL, 0L);
        values.put(COL_UPDATED, now);
        return values;
    }

    private void expireOne(String id, long now, String reason) {
        int changed = store.getWritableDatabase().update(TABLE, failedValues(reason, now),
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
                LEASE_OWNER_SELECTION,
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
                        COL_ATTEMPTS, COL_CREATED, COL_UPDATED, COL_DEADLINE, COL_LEASE_UNTIL},
                COL_ID + "=?", new String[]{id}, null, null, null, "1");
        try {
            if (!cursor.moveToFirst()) return null;
            return new Job(id, cursor.getString(0), cursor.getString(1),
                    cursor.isNull(2) ? null : cursor.getString(2),
                    cursor.isNull(3) ? null : cursor.getString(3),
                    cursor.isNull(4) ? null : cursor.getString(4),
                    cursor.getInt(5), cursor.getLong(6), cursor.getLong(7), cursor.getLong(8), cursor.getLong(9));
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

    private static Bundle notFound() {
        Bundle reply = ok();
        reply.putBoolean(MiMoProtocol.KEY_FOUND, false);
        return reply;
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
        final long leaseUntil;

        Job(String id, String requestHash, String state, String result, String error,
                String worker, int attempts, long createdAt, long updatedAt, long deadlineAt, long leaseUntil) {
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
            this.leaseUntil = leaseUntil;
        }
    }

    private static final class WaitSlot {
        int references;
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
