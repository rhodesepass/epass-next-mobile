package cc.iccmc.epass.cast;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.net.Network;
import android.os.*;
import android.view.Surface;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;

public final class ProjectionService extends Service {
    private static final String CHANNEL = "projection", STOP = "stop";
    private CastApp app;
    private volatile boolean stopping;
    private CastLauncher.ManagedSession managedOwner;
    private volatile long progress;
    private final Socket socket = new Socket();
    private boolean launched;
    private boolean finished; // main thread
    private final Runnable stopTimeout = () -> finishSession("已停止投屏，未收到设备的结束回执。", null);
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (stopping || finished) return;
            if (SystemClock.elapsedRealtime() - progress > 10000)
                finishSession("投屏超时，请确认 ePass 无线副屏已打开，网络可达。", null);
            else app.main.postDelayed(this, 1000);
        }
    };

    static void stop(Context context) {
        context.startService(new Intent(context, ProjectionService.class).setAction(STOP));
    }

    @Override public void onCreate() {
        super.onCreate();
        app = CastApp.get(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            if (!launched) stopSelf();
            else requestStop();
            return START_NOT_STICKY;
        }
        if (launched) return START_NOT_STICKY;
        launched = true;
        managedOwner = app.managed;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "无线投屏", NotificationManager.IMPORTANCE_LOW));
        PendingIntent end = PendingIntent.getService(this, 1, new Intent(this, ProjectionService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share).setContentTitle("ePass 无线投屏")
                .setContentText("屏幕共享中").setOngoing(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "停止投屏", end).build()).build();
        try { startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION); }
        catch (RuntimeException e) {
            finished = true;
            app.casting = false;
            if (managedOwner != null && app.managed == managedOwner) app.reset();
            app.show("系统拒绝启动屏幕共享服务。");
            stopSelf();
            return START_NOT_STICKY;
        }
        Intent result = intent.getParcelableExtra("capture");
        DeviceClient.Session session = app.session;
        Network network = app.network;
        boolean systemNetwork = app.usesSystemNetwork();
        progress = SystemClock.elapsedRealtime();
        app.main.postDelayed(watchdog, 1000);
        new Thread(() -> project(result, session, network, systemNetwork), "epass-projection").start();
        return START_NOT_STICKY;
    }

    private void requestStop() {
        if (finished) return;
        if (app.routeFailure != null) {
            stopTimeout.run();
            return;
        }
        if (stopping) return;
        stopping = true;
        app.main.removeCallbacks(watchdog);
        // 写入可能被 TCP 背压阻塞，先留时间发送 END1 和接收板端的翻页回执。
        app.show("正在结束投屏，等待 ePass 回执…");
        app.main.postDelayed(stopTimeout, 9000);
    }

    private void closeSocket() { try { socket.close(); } catch (IOException ignored) {} }

    private void firstFrame(String message) {
        app.main.post(() -> {
            if (stopping || app.managed != managedOwner) return;
            app.show(message);
            if (managedOwner != null) managedOwner.onFirstFrame();
        });
    }

    private static MediaCodec encoder() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 720, 1280);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
        f.setInteger(MediaFormat.KEY_BIT_RATE, CastBitrate.MAX);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 30f);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || info.isAlias()) continue;
            MediaCodec codec = null;
            try {
                if (!info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).isFormatSupported(f)) continue;
                codec = MediaCodec.createByCodecName(info.getName());
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return codec;
            } catch (IllegalArgumentException | IllegalStateException | IOException ignored) {
                if (codec != null) codec.release();
            }
        }
        return null;
    }

    private void project(Intent result, DeviceClient.Session session, Network network, boolean systemNetwork) {
        MediaProjection projection = null;
        VirtualDisplay screen = null;
        Surface surface = null;
        MediaCodec codec = null;
        SoftwareEncoder software = null;
        DeviceClient.Problem failure = null;
        String summary = "已停止投屏。";
        try {
            if (session == null || (!systemNetwork && network == null) || result == null) throw DeviceClient.problem(401, "");
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, result);
            if (projection == null) throw new DeviceClient.Problem("屏幕共享授权已失效。", false);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { requestStop(); }
            }, app.main);
            codec = encoder();
            if (codec != null) {
                try {
                    surface = codec.createInputSurface();
                    codec.start();
                } catch (RuntimeException e) {
                    if (surface != null) surface.release();
                    surface = null;
                    codec.release();
                    codec = null;
                }
            }
            if (codec == null) software = new SoftwareEncoder();
            try (Socket stream = DeviceClient.connectStream(network, session, socket)) {
                screen = projection.createVirtualDisplay("ePass", 720, 1280, getResources().getDisplayMetrics().densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        software == null ? surface : software.reader.getSurface(), null, null);
                if (screen == null) throw new DeviceClient.Problem("系统未能创建共享屏幕。", false);
                DisplayStream sender = new DisplayStream(stream.getOutputStream());
                long started = SystemClock.elapsedRealtime();
                if (codec != null) {
                    try {
                        drain(codec, sender);
                    } catch (DeviceClient.Problem | MediaCodec.CodecException e) {
                        if (sender.frames != 0) throw e;
                        software = new SoftwareEncoder();
                        screen.setSurface(software.reader.getSurface());
                        codec.release();
                        codec = null;
                        sender = new DisplayStream(stream.getOutputStream());
                    }
                }
                if (software != null) {
                    long first = SystemClock.elapsedRealtime(), last = first;
                    while (!stopping) {
                        long tick = SystemClock.elapsedRealtime();
                        int before = sender.frames;
                        software.sendLatest(sender);
                        if (before != sender.frames) {
                            if (before == 0) firstFrame("正在投屏 · 720 × 1280 · 软件编码");
                            last = tick;
                        } else if (tick - last >= 1000) { sender.ping(); last = tick; }
                        if (sender.frames == 0 && tick - first > 10000)
                            throw new DeviceClient.Problem("系统没有送出共享画面，请重新授权后重试。", false);
                        progress = SystemClock.elapsedRealtime();
                        SystemClock.sleep(Math.max(1, 67 - (progress - tick)));
                    }
                }
                sender.end();
                stream.shutdownOutput();
                stream.setSoTimeout(7500);
                long ack = Integer.toUnsignedLong(Integer.reverseBytes(new DataInputStream(stream.getInputStream()).readInt()));
                android.util.Log.d("ePassCast", "sent=" + sender.frames + " shown=" + ack +
                        " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                summary = "投屏已结束，ePass 确认显示 " + ack + " 帧。";
                if (ack != sender.frames) summary += " 手机发送 " + sender.frames + " 帧。";
            }
        } catch (DeviceClient.Problem e) {
            failure = e;
        } catch (IOException e) {
            summary = stopping ? "已停止投屏，未收到设备的结束回执。" : "投屏连接中断，请确认 ePass 无线副屏已打开，网络可达。";
        } catch (RuntimeException e) {
            summary = "屏幕共享或 HEVC 编码启动失败，请重新授权后重试。";
        } finally {
            stopping = true;
            closeSocket();
            // MediaCodec.release and VirtualDisplay.release can block indefinitely.
            // The network and input owner must be released independently on main.
            String message = summary;
            DeviceClient.Problem problem = failure;
            ProjectionCleanup.release(() -> app.main.post(() -> finishSession(message, problem)),
                projection == null ? null : projection::stop,
                screen == null ? null : screen::release,
                codec == null ? null : codec::release,
                surface == null ? null : surface::release,
                software == null ? null : software::close);
        }
    }

    private void finishSession(String message, DeviceClient.Problem problem) {
        if (finished) return;
        finished = true;
        stopping = true;
        app.main.removeCallbacks(watchdog);
        app.main.removeCallbacks(stopTimeout);
        closeSocket();
        try {
            if (app.managed != null && app.managed != managedOwner) return;
            app.casting = false;
            if (app.managed != null || (app.observer == null && (app.joinSsid != null || app.usesSystemNetwork())))
                app.reset();
            if (app.routeFailure != null) {
                app.show(app.routeFailure);
                app.routeFailure = null;
            } else if (problem != null) app.failure(problem);
            else app.show(message);
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void drain(MediaCodec codec, DisplayStream sender) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        CastBitrate bitrate = new CastBitrate();
        long start = SystemClock.elapsedRealtime();
        long lastPacket = start;
        while (!stopping) {
            int index = codec.dequeueOutputBuffer(info, 100_000);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                for (int i = 0; f.containsKey("csd-" + i); i++) sender.accept(f.getByteBuffer("csd-" + i));
            } else if (index >= 0) {
                try {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0)
                        throw DisplayStream.incompatible("编码器输出了不完整的访问单元");
                    if (info.size > 0) {
                        ByteBuffer bytes = codec.getOutputBuffer(index);
                        bytes.position(info.offset).limit(info.offset + info.size);
                        int before = sender.frames;
                        long sendStart = SystemClock.elapsedRealtime();
                        sender.accept(bytes);
                        if (before == 0 && sender.frames > 0)
                            firstFrame("正在投屏 · 720 × 1280");
                        lastPacket = SystemClock.elapsedRealtime();
                        if (bitrate != null && sender.frames != before) {
                            int target = bitrate.sent(sendStart, lastPacket, info.size);
                            if (target != 0) {
                                Bundle params = new Bundle();
                                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target);
                                try {
                                    codec.setParameters(params);
                                    android.util.Log.d("ePassCast", "frame=" + sender.frames + " bitrate=" + target);
                                } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
                                    bitrate = null;
                                }
                            }
                        }
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } finally { codec.releaseOutputBuffer(index, false); }
            }
            long now = SystemClock.elapsedRealtime();
            if (sender.frames == 0 && now - start > 8000)
                throw DisplayStream.incompatible("未产生首帧");
            if (now - lastPacket >= 1000) { sender.ping(); lastPacket = now; }
            progress = now;
            if (socket.isClosed()) throw new IOException();
        }
    }

    @Override public void onDestroy() {
        try {
            if (launched) finishSession("已停止投屏。", null);
        } finally {
            super.onDestroy();
        }
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
