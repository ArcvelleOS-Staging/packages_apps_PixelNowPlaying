package com.google.android.apps.pixel.nowplaying.port;

import android.app.Activity;
import android.app.Application;
import android.app.BroadcastOptions;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.provider.Settings;
import android.util.Log;

import com.google.android.apps.pixel.nowplaying.port.ProtoHelper.RecognizedTrack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Self-contained implementation of com.google.android.apps.miphone.astrea.nowplaying.aidl.INowPlayingRelayService
 * embedded directly inside the standalone 2026 Pixel Now Playing APK.
 */
public class StandaloneNowPlayingRelayService extends Service {
    private static final String TAG = "NowPlayingRelaySvc";
    private static final String DESCRIPTOR_RELAY =
            "com.google.android.apps.miphone.astrea.nowplaying.aidl.INowPlayingRelayService";
    private static final String DESCRIPTOR_IMPORT_CALLBACK =
            "com.google.android.apps.miphone.astrea.nowplaying.aidl.INowPlayingImportCallback";
    private static final String DESCRIPTOR_ENABLED_CALLBACK =
            "com.google.android.apps.miphone.astrea.nowplaying.aidl.INowPlayingEnabledCallback";
    private static final String DESCRIPTOR_AGA_STATUS_CALLBACK =
            "com.google.android.apps.miphone.astrea.nowplaying.aidl.IAgaFingerprinterStatusCallback";

    private static volatile Activity currentResumedActivity;
    private static boolean lifecycleRegistered = false;

    public static synchronized void ensureActivityTracker(Application app) {
        if (lifecycleRegistered || app == null) return;
        lifecycleRegistered = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                currentResumedActivity = activity;
            }

            @Override
            public void onActivityStarted(Activity activity) {
                currentResumedActivity = activity;
            }

            @Override
            public void onActivityResumed(Activity activity) {
                currentResumedActivity = activity;
            }

            @Override
            public void onActivityPaused(Activity activity) {
                if (currentResumedActivity == activity) currentResumedActivity = null;
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                if (currentResumedActivity == activity) {
                    currentResumedActivity = null;
                }
            }
        });
    }

    private final ExecutorService worker = Executors.newCachedThreadPool();
    private StandaloneNowPlayingEngine engine;
    private volatile IBinder importCallbackBinder;
    private final AtomicInteger identifyRequest = new AtomicInteger();

    private final ExecutorService historyWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService artworkWorker = Executors.newSingleThreadExecutor();
    private final ContentObserver historyObserver = new ContentObserver(
            new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            importNewTracks();
        }
    };
    private boolean observingHistory;

    private synchronized void importNewTracks() {
        IBinder callback = importCallbackBinder;
        if (callback == null || historyWorker.isShutdown()) return;
        historyWorker.execute(() -> {
            if (callback != importCallbackBinder || !engine.isNowPlayingEnabled()) return;
            // Only rows imported in this pass, regardless of the UI's timestamp cursor.
            List<RecognizedTrack> tracks = engine.getHistoryAfterTimestamp(Long.MAX_VALUE);
            if (callback != importCallbackBinder || tracks.isEmpty()) return;
            sendDataImportUpdate(tracks);
            requestArtwork(tracks, callback);
        });
    }

    private synchronized void requestArtwork(List<RecognizedTrack> tracks, IBinder callback) {
        if (artworkWorker.isShutdown()) return;
        int requested = 0;
        for (RecognizedTrack track : tracks) {
            if (!track.albumArtUrl.isEmpty() || !track.mediaId.startsWith("sysui_")) continue;
            artworkWorker.execute(() -> {
                if (callback == importCallbackBinder && engine.isNowPlayingEnabled()
                        && engine.fillMissingArtwork(track) && callback == importCallbackBinder) {
                    sendDataImportUpdate(Collections.singletonList(track));
                }
            });
            if (++requested == 5) break;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureActivityTracker(getApplication());
        engine = StandaloneNowPlayingEngine.getInstance(getApplicationContext());
        try {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor("now_playing_history"), false, historyObserver);
            observingHistory = true;
        } catch (SecurityException e) {
            Log.w(TAG, "Live history unavailable, using history requests", e);
        }
    }

    @Override
    public synchronized void onDestroy() {
        importCallbackBinder = null;
        if (observingHistory) getContentResolver().unregisterContentObserver(historyObserver);
        historyWorker.shutdown();
        artworkWorker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return relayBinder;
    }

    private final Binder relayBinder = new Binder() {
        {
            attachInterface(new IInterface() {
                @Override
                public IBinder asBinder() {
                    return relayBinder;
                }
            }, DESCRIPTOR_RELAY);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) {
                    reply.writeString(DESCRIPTOR_RELAY);
                }
                return true;
            }
            if (code > 0 && code <= 16777215) {
                data.enforceInterface(DESCRIPTOR_RELAY);
            }

            switch (code) {
                case 2: { // registerCallback(INowPlayingImportCallback)
                    importCallbackBinder = data.readStrongBinder();
                    importNewTracks();
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case 3: { // setFavoriteStateOnMediaIds(List<String>, boolean)
                    List<String> ids = data.createStringArrayList();
                    boolean fav = data.readInt() != 0;
                    if (reply != null) reply.writeNoException();
                    worker.execute(() -> engine.setFavoriteStateOnMediaIds(ids, fav));
                    return true;
                }
                case 4: { // setDefaultMediaPlayer(String)
                    String pkg = data.readString();
                    if (reply != null) reply.writeNoException();
                    engine.setDefaultMediaPlayer(pkg);
                    return true;
                }
                case 5: { // unregisterCallback()
                    importCallbackBinder = null;
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case 6: { // requestRecognitionHistory()
                    if (reply != null) reply.writeNoException();
                    queueHistoryPage(0L, false, 0L);
                    return true;
                }
                case 7: { // requestRecognitionHistoryAfterTimestamp(long)
                    long ts = data.readLong();
                    if (reply != null) reply.writeNoException();
                    queueHistoryPage(ts, false, 0L);
                    return true;
                }
                case 8: { // setNowPlayingEnabled(boolean)
                    boolean enabled = data.readInt() != 0;
                    if (reply != null) reply.writeNoException();
                    engine.setNowPlayingEnabled(enabled);
                    return true;
                }
                case 9: { // isNowPlayingEnabled(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, engine.isNowPlayingEnabled());
                    return true;
                }
                case 10: { // startMusicRecognition()
                    if (reply != null) reply.writeNoException();
                    int request = identifyRequest.incrementAndGet();
                    Activity origin = currentResumedActivity;
                    worker.execute(() -> {
                        RecognizedTrack track = queryLocalTrack();
                        if (request != identifyRequest.get()) return;
                        if (!engine.isNowPlayingEnabled() || origin == null
                                || origin != currentResumedActivity) {
                            sendMusicStateUpdate(false, null);
                            return;
                        }
                        if (track != null) {
                            engine.saveTrackToHistory(track);
                        } else {
                            requestMicPermissionIfNeeded();
                            track = engine.recognizeNow();
                        }
                        if (request != identifyRequest.get()) return;
                        if (track != null) {
                            // Import into Room DB first so HomeViewModel can observe the MediaMetadata entry
                            sendDataImportUpdate(Collections.singletonList(track));
                            try {
                                Thread.sleep(120);
                            } catch (InterruptedException ignored) {
                            }
                            IBinder callback = importCallbackBinder;
                            if (request != identifyRequest.get() || callback == null) return;
                            sendMusicStateUpdate(true, track);
                            // Keep a slow cover lookup off the recognition and history paths.
                            if (track.mediaId.startsWith("sysui_") && track.albumArtUrl.isEmpty()
                                    && origin == currentResumedActivity && engine.isNowPlayingEnabled()
                                    && engine.fillMissingArtwork(track)
                                    && callback == importCallbackBinder
                                    && engine.isNowPlayingEnabled()) {
                                sendDataImportUpdate(Collections.singletonList(track));
                                if (request == identifyRequest.get() && origin == currentResumedActivity) {
                                    sendMusicStateUpdate(true, track);
                                }
                            }
                        } else {
                            sendMusicStateUpdate(false, null);
                        }
                    });
                    return true;
                }
                case 11: { // requestAddTile()
                    if (reply != null) reply.writeNoException();
                    worker.execute(() -> sendTileAdded(0));
                    return true;
                }
                case 12: { // isOnboardingConsentAcknowledged(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, true);
                    return true;
                }
                case 13: { // hasAgaFingerprinterConfirmation(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, true);
                    return true;
                }
                case 14: { // hasPacks(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, engine.hasPacks());
                    return true;
                }
                case 15: { // enableOnDemand()
                    if (reply != null) reply.writeNoException();
                    engine.setOnDemandEnabled(true);
                    engine.setNowPlayingEnabled(true);
                    return true;
                }
                case 16: { // isOnDemandEnabled(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, engine.isOnDemandEnabled());
                    return true;
                }
                case 17: { // removeByTimestamps(List)
                    ArrayList<Object> list = new ArrayList<>();
                    data.readList(list, getClass().getClassLoader());
                    if (reply != null) reply.writeNoException();
                    worker.execute(() -> engine.removeByTimestamps(list));
                    return true;
                }
                case 18: { // removeByTrackIds(List<String>)
                    List<String> ids = data.createStringArrayList();
                    if (reply != null) reply.writeNoException();
                    worker.execute(() -> engine.removeByTrackIds(ids));
                    return true;
                }
                case 19: { // getInterfaceVersion()
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(5);
                    }
                    return true;
                }
                case 20: { // getDefaultMediaPlayer(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendStringCallback(cb, engine.getDefaultMediaPlayer());
                    return true;
                }
                case 21: { // setNotificationsEnabled(boolean)
                    boolean enabled = data.readInt() != 0;
                    if (reply != null) reply.writeNoException();
                    engine.setNotificationsEnabled(enabled);
                    return true;
                }
                case 22: { // isNotificationsEnabledSetting(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, engine.isNotificationsEnabled());
                    return true;
                }
                case 23: { // areSystemNotificationsEnabled(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, true);
                    return true;
                }
                case 24: { // requestRecognitionHistoryWithAck(long)
                    long ts = data.readLong();
                    if (reply != null) reply.writeNoException();
                    queueHistoryPage(ts, true, System.currentTimeMillis());
                    return true;
                }
                case 25: // ackDataImport(long)
                case 26: { // nackDataImport(long)
                    data.readLong();
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case 27: { // isMultiUserSupported(INowPlayingEnabledCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendBooleanCallback(cb, true);
                    return true;
                }
                case 28: { // getAgaFingerprinterStatus(IAgaFingerprinterStatusCallback)
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    sendAgaStatusCallback(cb, 1); // 1 = CONFIRMED
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    };

    // Only the foreground Identify button asks for local playback. Do not read a
    // previous history item or request broad media control privileges.
    private RecognizedTrack queryLocalTrack() {
        if (Build.VERSION.SDK_INT < 34 || !engine.isNowPlayingEnabled()) return null;
        Activity activity = currentResumedActivity;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;
        AtomicReference<Bundle> reply = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        try {
            Intent query = new Intent("com.android.systemui.nowplaying.QUERY_LOCAL_TRACK")
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            Bundle options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
            sendOrderedBroadcast(query, null, options, new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    reply.set(getResultExtras(false));
                    done.countDown();
                }
            }, null, 0, null, null);
            if (!done.await(500, TimeUnit.MILLISECONDS)) return null;
            Bundle data = reply.get();
            if (data == null) return null;
            String title = data.getString("title", "").trim();
            String artist = data.getString("artist", "").trim();
            if (title.isEmpty() || artist.isEmpty()) return null;
            RecognizedTrack track = new RecognizedTrack();
            track.title = title;
            track.artist = artist;
            track.album = data.getString("album", "").trim();
            track.albumArtUrl = StandaloneNowPlayingEngine.normalizeHttpsUrl(
                    data.getString("coverArt", ""));
            track.mediaId = "sysui_" + Math.abs((title + ":" + artist).hashCode());
            track.kgId = track.mediaId;
            track.recognitionState = 2;
            return track;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            Log.w(TAG, "Local track lookup unavailable", e);
        }
        return null;
    }

    private void requestMicPermissionIfNeeded() {
        try {
            if (checkSelfPermission("android.permission.RECORD_AUDIO") != PackageManager.PERMISSION_GRANTED) {
                Activity act = currentResumedActivity;
                if (act != null) {
                    act.runOnUiThread(() -> {
                        try {
                            act.requestPermissions(new String[]{
                                    "android.permission.RECORD_AUDIO",
                                    "android.permission.POST_NOTIFICATIONS"
                            }, 9001);
                        } catch (Throwable ignored) {
                        }
                    });
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void sendBooleanCallback(IBinder cb, boolean value) {
        if (cb == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR_ENABLED_CALLBACK);
            data.writeInt(value ? 1 : 0);
            cb.transact(2, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "sendBooleanCallback error", t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void sendStringCallback(IBinder cb, String value) {
        if (cb == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR_ENABLED_CALLBACK);
            data.writeString(value != null ? value : "");
            cb.transact(3, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "sendStringCallback error", t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void sendAgaStatusCallback(IBinder cb, int status) {
        if (cb == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR_AGA_STATUS_CALLBACK);
            data.writeInt(status);
            cb.transact(2, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "sendAgaStatusCallback error", t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private synchronized void queueHistoryPage(long since, boolean withToken, long token) {
        if (!historyWorker.isShutdown()) {
            historyWorker.execute(() -> sendHistoryPage(since, withToken, token));
        }
    }

    private void sendHistoryPage(long afterTimestamp, boolean withToken, long token) {
        IBinder cb = importCallbackBinder;
        if (cb == null) return;
        List<RecognizedTrack> tracks = engine.getHistoryAfterTimestamp(afterTimestamp);
        sendHistory(cb, tracks, withToken, token);
        requestArtwork(tracks, cb);
    }

    private void sendDataImportUpdate(List<RecognizedTrack> tracks) {
        IBinder cb = importCallbackBinder;
        if (cb != null) sendHistory(cb, tracks, false, 0L);
    }

    private void sendHistory(IBinder cb, List<RecognizedTrack> tracks, boolean withToken, long token) {
        List<byte[]> pages = ProtoHelper.encodeHistoryPages(tracks);
        for (int i = 0; i < pages.size(); i++) {
            if (cb != importCallbackBinder) return;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR_IMPORT_CALLBACK);
                data.writeByteArray(pages.get(i));
                // Only the last callback completes a tokenized request.
                if (withToken && i == pages.size() - 1) {
                    data.writeLong(token);
                    cb.transact(8, data, reply, 0);
                } else {
                    cb.transact(2, data, reply, 0);
                    reply.readException();
                }
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Unable to deliver Now Playing history", e);
                return;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
    }

    private void sendMusicStateUpdate(boolean recognized, RecognizedTrack track) {
        IBinder cb = importCallbackBinder;
        if (cb == null) return;
        byte[] protoBytes = ProtoHelper.encodeAmbientMusicState(recognized, track, engine.getDefaultMediaPlayer());
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR_IMPORT_CALLBACK);
            data.writeByteArray(protoBytes);
            cb.transact(5, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "sendMusicStateUpdate error", t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void sendTileAdded(int result) {
        IBinder cb = importCallbackBinder;
        if (cb == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR_IMPORT_CALLBACK);
            data.writeInt(result);
            cb.transact(6, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "sendTileAdded error", t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
