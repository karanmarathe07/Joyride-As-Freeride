package inc.`fun`.joyride.wake

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

class AssistantService : VoiceInteractionService() {
    companion object {
        internal var active: AssistantService? = null
            private set
    }
    override fun onReady() { super.onReady(); active = this }
    override fun onShutdown() { active = null; super.onShutdown() }
    override fun onDestroy() { if (active === this) active = null; super.onDestroy() }
}

class AssistantSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        object : VoiceInteractionSession(this) {
            override fun onPrepareShow(args: Bundle?, flags: Int) {
                super.onPrepareShow(args, flags)
                setUiEnabled(false)
            }

            override fun onShow(args: Bundle?, flags: Int) {
                super.onShow(args, flags)
                startAssistantActivity(Intent(context, VoiceQuestionActivity::class.java))
            }
        }
}
