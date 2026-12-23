package org.schabi.newpipe.player.helper;

import android.util.Log;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;

import org.schabi.newpipe.DownloaderImpl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Lightweight SponsorBlock client using the privacy-preserving hashed-prefix API.
 */
public final class SponsorBlockHelper {
    private static final String TAG = "SponsorBlockHelper";
    private static final String API_BASE = "https://sponsor.ajay.app/api/skipSegments/";
    private static final String CATEGORIES_QUERY =
            "?category=sponsor&category=selfpromo&category=interaction"
                    + "&category=intro&category=outro&category=preview&category=music_offtopic";
    private static final long MIN_SKIP_REMAINING_MS = 500L;

    private static final LruCache<String, List<Segment>> CACHE = new LruCache<>(50);

    private SponsorBlockHelper() {
    }

    public static final class Segment {
        public final long startMs;
        public final long endMs;
        @NonNull
        public final String category;

        public Segment(final long startMs, final long endMs, @NonNull final String category) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.category = category;
        }

        @NonNull
        public String getDisplayLabel() {
            switch (category) {
                case "sponsor":
                    return "sponsor";
                case "selfpromo":
                    return "self-promotion";
                case "interaction":
                    return "interaction reminder";
                case "intro":
                    return "intro";
                case "outro":
                    return "outro";
                case "preview":
                    return "preview/recap";
                case "music_offtopic":
                    return "non-music section";
                default:
                    return category;
            }
        }
    }

    @NonNull
    public static Single<List<Segment>> fetchSegments(@NonNull final String videoId) {
        final List<Segment> cached = CACHE.get(videoId);
        if (cached != null) {
            return Single.just(cached);
        }

        return Single.<List<Segment>>fromCallable(() -> {
            final List<Segment> doubleChecked = CACHE.get(videoId);
            if (doubleChecked != null) {
                return doubleChecked;
            }

            final String prefix = sha256Prefix4(videoId);
            final OkHttpClient client = DownloaderImpl.getInstance().getClient()
                    .newBuilder()
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build();

            final Request request = new Request.Builder()
                    .url(API_BASE + prefix + CATEGORIES_QUERY)
                    .get()
                    .build();

            try (Response response = client.newCall(request).execute()) {
                if (response.code() == 404) {
                    CACHE.put(videoId, Collections.emptyList());
                    return Collections.emptyList();
                }
                if (!response.isSuccessful()) {
                    Log.w(TAG, "SponsorBlock API returned HTTP " + response.code());
                    return Collections.emptyList();
                }
                final ResponseBody body = response.body();
                if (body == null) {
                    return Collections.emptyList();
                }

                final JsonArray entries = JsonParser.array().from(body.string());
                final List<Segment> result = parseSegmentsForVideo(entries, videoId);
                CACHE.put(videoId, result);
                return result;
            } catch (final Exception e) {
                Log.w(TAG, "SponsorBlock fetch failed for " + videoId, e);
                return Collections.emptyList();
            }
        }).subscribeOn(Schedulers.io());
    }

    @Nullable
    public static Segment findSegmentToSkip(@Nullable final List<Segment> segments,
                                              final long currentPositionMs) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        for (final Segment segment : segments) {
            if (currentPositionMs >= segment.startMs
                    && currentPositionMs < segment.endMs - MIN_SKIP_REMAINING_MS) {
                return segment;
            }
        }
        return null;
    }

    @NonNull
    private static List<Segment> parseSegmentsForVideo(@NonNull final JsonArray entries,
                                                       @NonNull final String videoId) {
        for (int i = 0; i < entries.size(); i++) {
            final JsonObject entry = entries.getObject(i);
            if (entry == null || !videoId.equals(entry.getString("videoID"))) {
                continue;
            }
            final JsonArray rawSegments = entry.getArray("segments");
            if (rawSegments == null) {
                return Collections.emptyList();
            }
            final List<Segment> segments = new ArrayList<>(rawSegments.size());
            for (int j = 0; j < rawSegments.size(); j++) {
                final JsonObject obj = rawSegments.getObject(j);
                if (obj == null) {
                    continue;
                }
                final String actionType = obj.getString("actionType", "skip");
                if (!"skip".equals(actionType)) {
                    continue;
                }
                final JsonArray times = obj.getArray("segment");
                if (times == null || times.size() < 2) {
                    continue;
                }
                final long startMs = Math.round(times.getDouble(0) * 1000.0);
                final long endMs = Math.round(times.getDouble(1) * 1000.0);
                if (endMs > startMs) {
                    final String category = obj.getString("category", "sponsor");
                    segments.add(new Segment(startMs, endMs, category));
                }
            }
            return Collections.unmodifiableList(segments);
        }
        return Collections.emptyList();
    }

    @NonNull
    private static String sha256Prefix4(@NonNull final String input) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
        final StringBuilder hex = new StringBuilder(4);
        for (int i = 0; i < 2; i++) {
            final String h = Integer.toHexString(0xff & hash[i]);
            if (h.length() == 1) {
                hex.append('0');
            }
            hex.append(h);
        }
        return hex.toString();
    }
}
