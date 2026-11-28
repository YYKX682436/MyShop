package aikayun.muchen.shop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/** Shell-only test entry, compiled exclusively into the isolated debug application. */
class DebugTimelineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val activity = DebugTimeline.activity.get()
        val field = ShopActivity::class.java.getDeclaredField("glassSource").apply { isAccessible=true }
        val source = activity?.let { field.get(it) as WebGlassSource }
        if (intent.hasExtra("freeze")) source?.debugFrozen=intent.getBooleanExtra("freeze",false)
        val file = java.io.File(context.getExternalFilesDir(null),"timeline.json")
        file.writeText(JSONObject().put("events",DebugTimeline.json()).put("source",source?.debugMetrics()).toString(2))
    }
}
