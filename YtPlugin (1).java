package app.syraget;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import kotlin.Unit;

/** Bridges the web UI to yt-dlp (youtubedl-android). Runs on the phone, so downloads use the user's own connection. */
@CapacitorPlugin(name = "Yt")
public class YtPlugin extends Plugin {
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private boolean ready = false;

    private synchronized void ensureInit() throws Exception {
        if (ready) return;
        YoutubeDL.getInstance().init(getContext());
        FFmpeg.getInstance().init(getContext());
        ready = true;
    }

    private static String msg(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m.length() > 400 ? m.substring(0, 400) : m;
    }

    private static String formatFor(String q) {
        switch (q) {
            case "1080": return "bv*[height<=1080]+ba/b[height<=1080]/b";
            case "720": return "bv*[height<=720]+ba/b[height<=720]/b";
            case "480": return "bv*[height<=480]+ba/b[height<=480]/b";
            case "360": return "bv*[height<=360]+ba/b[height<=360]/b";
            default: return "bv*+ba/b";
        }
    }

    @PluginMethod
    public void getShared(PluginCall call) {
        JSObject o = new JSObject();
        o.put("text", MainActivity.takeShared());
        call.resolve(o);
    }

    @PluginMethod
    public void info(PluginCall call) {
        final String url = call.getString("url");
        if (url == null || url.trim().isEmpty()) { call.reject("no url"); return; }
        pool.execute(() -> {
            try {
                ensureInit();
                YoutubeDLRequest req = new YoutubeDLRequest(url.trim());
                req.addOption("--dump-single-json");
                req.addOption("--no-playlist");
                req.addOption("--no-warnings");
                YoutubeDLResponse res = YoutubeDL.getInstance().execute(req);
                JSONObject j = new JSONObject(res.getOut());
                JSObject out = new JSObject();
                out.put("title", j.optString("title"));
                out.put("thumbnail", j.optString("thumbnail"));
                out.put("duration", j.optDouble("duration", 0));
                out.put("uploader", j.optString("uploader"));
                out.put("site", j.optString("extractor_key"));
                call.resolve(out);
            } catch (Throwable t) {
                call.reject(msg(t));
            }
        });
    }

    @PluginMethod
    public void download(PluginCall call) {
        final String url = call.getString("url");
        final String q = call.getString("quality", "best");
        final String id = call.getString("id", "dl");
        if (url == null || url.trim().isEmpty()) { call.reject("no url"); return; }
        pool.execute(() -> {
            try {
                ensureInit();
                File dir = new File(getContext().getExternalFilesDir(null), "dl/" + id);
                dir.mkdirs();
                YoutubeDLRequest req = new YoutubeDLRequest(url.trim());
                req.addOption("--no-playlist");
                req.addOption("--no-mtime");
                req.addOption("-o", dir.getAbsolutePath() + "/%(title).80B [%(id)s].%(ext)s");
                boolean audio = "audio".equals(q);
                if (audio) {
                    req.addOption("-x");
                    req.addOption("--audio-format", "mp3");
                } else {
                    req.addOption("-f", formatFor(q));
                    req.addOption("--merge-output-format", "mp4");
                }
                YoutubeDL.getInstance().execute(req, id, (progress, eta, line) -> {
                    JSObject e = new JSObject();
                    e.put("id", id);
                    e.put("progress", progress.doubleValue());
                    e.put("eta", eta.longValue());
                    notifyListeners("progress", e);
                    return Unit.INSTANCE;
                });
                File best = null;
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        String n = f.getName();
                        if (n.endsWith(".part") || n.endsWith(".ytdl") || n.endsWith(".temp")) continue;
                        if (best == null || f.length() > best.length()) best = f;
                    }
                }
                if (best == null) throw new Exception("لم يُنتج ملف");
                String where = saveToGallery(best, audio);
                JSObject out = new JSObject();
                out.put("name", best.getName());
                out.put("path", where);
                call.resolve(out);
            } catch (Throwable t) {
                call.reject(msg(t));
            }
        });
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        String id = call.getString("id", "dl");
        try { YoutubeDL.getInstance().destroyProcessById(id); } catch (Throwable ignored) { }
        call.resolve();
    }

    @PluginMethod
    public void update(PluginCall call) {
        pool.execute(() -> {
            try {
                ensureInit();
                Object status = YoutubeDL.getInstance().updateYoutubeDL(getContext());
                JSObject o = new JSObject();
                o.put("status", String.valueOf(status));
                call.resolve(o);
            } catch (Throwable t) {
                call.reject(msg(t));
            }
        });
    }

    /** Copies the finished file into the public gallery (Movies/Syra or Music/Syra) and removes the temp copy. */
    private String saveToGallery(File f, boolean audio) throws Exception {
        if (Build.VERSION.SDK_INT < 29) {
            return f.getAbsolutePath(); // old Android: leave it in the app folder
        }
        String name = f.getName();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime == null) mime = audio ? "audio/mpeg" : "video/mp4";
        ContentResolver cr = getContext().getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, (audio ? "Music/" : "Movies/") + "Syra");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri coll = audio ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                         : MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri u = cr.insert(coll, v);
        if (u == null) throw new Exception("تعذر الحفظ في المعرض");
        try (OutputStream os = cr.openOutputStream(u); InputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(u, v, null, null);
        f.delete();
        File parent = f.getParentFile();
        if (parent != null) parent.delete();
        return (audio ? "Music/" : "Movies/") + "Syra/" + name;
    }
}
