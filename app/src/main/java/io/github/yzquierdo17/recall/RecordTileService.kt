package io.github.yzquierdo17.recall

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile that pauses or resumes automatic recording. */
class RecordTileService : TileService() {

    override fun onStartListening() = update()

    override fun onClick() {
        val prefs = Prefs(this)
        prefs.autoRecord = !prefs.autoRecord
        CallMonitorService.refresh(this)
        update()
    }

    private fun update() {
        val tile = qsTile ?: return
        val on = Prefs(this).autoRecord
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Call recording"
        if (android.os.Build.VERSION.SDK_INT >= 29) tile.subtitle = if (on) "Auto" else "Paused"
        tile.updateTile()
    }
}
