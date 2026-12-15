package dev.sfehhrths.ekispertwear

import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService
import dev.sfehhrths.ekispertwear.shared.DataLayer
import dev.sfehhrths.ekispertwear.shared.UpdateLayer
import dev.sfehhrths.ekispertwear.update.SelfUpdater

/**
 * Woken by Play services whenever the phone writes `/ekispert/course` or the self-update offer,
 * and when the self-update download finishes.
 */
class CourseListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        CourseStore.init(this)
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val item = event.dataItem
            when (item.uri.path) {
                DataLayer.COURSE_PATH -> {
                    val json = DataMapItem.fromDataItem(item).dataMap.getString(DataLayer.KEY_JSON) ?: continue
                    CourseStore.update(this, json)
                }
                UpdateLayer.OFFER_PATH -> SelfUpdater.saveOffer(this, item)
            }
        }
        // Any event from the phone means it is in reach: a good moment to move an update along.
        SelfUpdater.poke(this)
    }

    override fun onInputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        if (channel.path == UpdateLayer.APK_CHANNEL_PATH) SelfUpdater.onInputClosed(this, channel, closeReason)
    }
}
