package com.velotrans.app.service

import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Quick Settings Tile toggling VeloTrans bubble instantaneously via VeloAccessibilityService.
 */
class VeloTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (!VeloAccessibilityService.isServiceRunning()) {
            Toast.makeText(
                this,
                "Hãy bật VeloTrans trong Trợ năng (Accessibility)",
                Toast.LENGTH_SHORT
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            } catch (_: Exception) {
            }
            refreshTile()
            return
        }
        VeloAccessibilityService.toggleBubble()
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val active = VeloAccessibilityService.isBubbleVisible()
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "VeloTrans"
        tile.subtitle = when {
            !VeloAccessibilityService.isServiceRunning() -> "Chưa bật Trợ năng"
            active -> "Đang bật"
            else -> "Đang ẩn"
        }
        tile.updateTile()
    }
}
