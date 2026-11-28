package aikayun.muchen.shop

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** Bounded, in-memory diagnostics. No release file writes, logging, receiver or JS bridge. */
internal object DebugTimeline {
    private val entries = ArrayList<JSONObject>()
    var activity = java.lang.ref.WeakReference<ShopActivity>(null)
    @Synchronized fun mark(name: String, detail: String = "") {
        if (!BuildConfig.DEBUG || entries.size >= 6000) return
        entries.add(JSONObject().put("event",name).put("detail",detail)
            .put("elapsedNs",SystemClock.elapsedRealtimeNanos()).put("uptimeMs",SystemClock.uptimeMillis()).put("wallMs",System.currentTimeMillis()))
    }
    @Synchronized fun json(): JSONArray = JSONArray(entries.toList())
}
