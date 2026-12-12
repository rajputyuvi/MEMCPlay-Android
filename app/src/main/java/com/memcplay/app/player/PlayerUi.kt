package com.memcplay.app.player

import com.memcplay.app.memc.AspectMode
import com.memcplay.app.memc.MemcEngine
import com.memcplay.app.memc.MemcSmoothness
import com.memcplay.app.memc.MemcStatus
import com.memcplay.app.memc.MemcTarget

/** What the player screen shows and can do. [PlayerController] is the real one. */
interface PlayerUi {
    val isPlaying: Boolean
    val isBuffering: Boolean
    val currentTime: Double
    val duration: Double
    val rate: Float
    val isHoldingSpeed: Boolean
    var errorMessage: String?
    val subtitleTracks: List<PlayerController.Track>
    val audioTracks: List<PlayerController.Track>
    val selectedSubtitle: Int
    val selectedAudio: Int
    val externalSubtitleName: String?
    val subtitleDelay: Double
    val volumeBoost: Int
    val aspect: AspectMode
    val memcTarget: MemcTarget
    val memcSmoothness: MemcSmoothness
    val memcStatus: MemcStatus?
    val memcEngine: MemcEngine

    fun togglePlay()
    fun seek(seconds: Double)
    fun skip(by: Double)
    fun changeRate(value: Float)
    fun beginHoldSpeed()
    fun endHoldSpeed()
    fun changeAspect(mode: AspectMode)
    fun selectSubtitle(id: Int)
    fun selectAudio(id: Int)
    fun adjustSubtitleDelay(by: Double)
    fun changeVolumeBoost(percent: Int)
    fun changeMemcTarget(target: MemcTarget)
    fun changeMemcSmoothness(value: MemcSmoothness)
    fun changeMemcEngine(value: MemcEngine)
}
