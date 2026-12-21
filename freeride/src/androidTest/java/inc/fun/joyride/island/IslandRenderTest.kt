package inc.`fun`.joyride.island

import android.content.Context
import android.graphics.*
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ContextThemeWrapper
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.agent.engine.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

class IslandRenderTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = ContextThemeWrapper(instrument.targetContext,android.R.style.Theme_Material)
    private fun dp(n: Int) = (n*context.resources.displayMetrics.density).roundToInt()
    private fun layout(v: View,w: Int,h: Int) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY))
        v.layout(0,0,w,h)
    }

    @Test fun renderProductionViewsAndMeasureDrawCost() {
        instrument.runOnMainSync {
            val settings = IslandSettings(context)
            val sheet = Bitmap.createBitmap(dp(360),dp(600),Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f,0f,sheet.width.toFloat(),sheet.height.toFloat(),0xffe2e4dd.toInt(),0xff879eab.toInt(),Shader.TileMode.CLAMP)
            }
            canvas.drawPaint(fill)
            val capsule = IslandCapsule(context)
            val phases = listOf(AgentPhase.IDLE,AgentPhase.LISTENING,AgentPhase.THINKING,AgentPhase.ACTING,AgentPhase.VERIFYING,
                AgentPhase.SPEAKING,AgentPhase.RECOVERING,AgentPhase.DONE,AgentPhase.ERROR,AgentPhase.ACTING)
            phases.forEachIndexed { i,phase ->
                val expanded = i == phases.lastIndex
                val p = TaskProgress(phase=phase,title="Find a route home", detail="Open Maps")
                capsule.render(p,settings,expanded,false,false,"Opening app")
                val audio = phase == AgentPhase.LISTENING || phase == AgentPhase.SPEAKING
                for (level in listOf(8,42,66,85,55,24,40)) capsule.meter(if (audio) level else -1)
                val w = dp(if (expanded) 310 else if (phase == AgentPhase.IDLE || phase == AgentPhase.DONE) 92 else 158)
                val h = dp(if (expanded) 124 else 38)
                layout(capsule,w,h); canvas.save()
                canvas.translate((sheet.width-w)/2f,dp(14+i*50).toFloat())
                capsule.draw(canvas); canvas.restore()
            }
            val output = File(context.getExternalFilesDir(null),"live-island-states.png")
            output.outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG,100,it) }
            sheet.recycle()

            capsule.render(TaskProgress(phase=AgentPhase.LISTENING),settings,false,false,false,null)
            layout(capsule,dp(142),dp(38))
            val target = Bitmap.createBitmap(capsule.width,capsule.height,Bitmap.Config.ARGB_8888)
            val c = Canvas(target)
            val durations = LongArray(1000)
            repeat(1100) { i ->
                capsule.meter(i % 100)
                val start = SystemClock.elapsedRealtimeNanos()
                capsule.draw(c)
                if (i >= 100) durations[i-100] = SystemClock.elapsedRealtimeNanos()-start
            }
            durations.sort()
            Log.i("IslandProfile","1000 software draws medianNs=${durations[500]} p95Ns=${durations[950]} processPssKiB=${Debug.getPss()}")
            target.recycle()
        }
    }
    @Test fun captureMaskScalesAndClearsAfterDetach() {
        val session = IslandSession()
        val bitmap = Bitmap.createBitmap(100,200,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        session.region(Rect(50,20,150,60),Rect(0,0,200,400))
        assertNotNull(session.mask(bitmap)); assertEquals(Color.BLACK,bitmap.getPixel(50,20))
        assertEquals(Color.WHITE,bitmap.getPixel(5,5))
        session.region(null,Rect()); assertNull(session.mask(bitmap)); bitmap.recycle()
    }
}
