import kotlinx.coroutines.delay
import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.colorBuffer
import org.openrndr.extra.fx.Post
import org.openrndr.extra.fx.blur.FrameBlur
import org.openrndr.extra.fx.blur.HashBlurDynamic
import org.openrndr.extra.gui.GUI
import org.openrndr.extra.gui.addTo
import org.openrndr.extra.noise.scatter
import org.openrndr.ffmpeg.PlayMode
import org.openrndr.ffmpeg.loadVideo
import org.openrndr.launch
import org.openrndr.math.Vector2
import org.openrndr.poissonfill.PoissonFill
import kotlin.time.Duration.Companion.milliseconds

fun main() {
    application {
        configure {
            width = 1920
            height = 1080
        }

        program {

            val gui = GUI()

            val source = drawer.bounds.scatter(6.0).map {
                Particle(it, Vector2.ZERO, ColorRGBa.WHITE, 3.0, 0)
            }
            val ts = TypedStippler(drawer, source).addTo(gui)
            ts.useSampleColor = true

            val video = loadVideo("data/videos/pqa9tbkacl7qhcbih8nb1ltr6g.mp4", mode = PlayMode.VIDEO)
            video.play()

            val i0 = colorBuffer(width, height)
            val result = colorBuffer(width, height)
            result.flipV = true

            val fb = FrameBlur().addTo(gui)
            val fbed = colorBuffer(width, height)

            val pf = PoissonFill()
            val hbd = HashBlurDynamic().addTo(gui)
            val hbdr = colorBuffer(width, height)

            video.ended.listen {
                launch {
                    delay(100.milliseconds)
                    video.seek(0.0)
                    video.play()
                }
            }

            extend(gui)
            extend {


                video.draw {
                    ts.apply(it, i0)
                    pf.apply(i0, result)
                    fb.apply(result, fbed)

                    hbd.apply(it, fbed, hbdr)
                }

                drawer.image(hbdr)
            }
        }
    }
}