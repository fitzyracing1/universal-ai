package ai.universal.runtime

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var driver: LocalSeedDriver
    private lateinit var status: TextView
    private lateinit var seedList: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        driver = LocalSeedDriver(this)
        buildScreen()
        refreshSeeds()
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 42, 28, 28)
            setBackgroundColor(Color.rgb(12, 18, 30))
        }
        fun heading(text: String, size: Float) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
        }
        page.addView(heading("UNIVERSAL AI", 28f))
        page.addView(heading("Local-first AI runtime · v0.1.0", 14f))
        status = heading("Seed Driver: ready", 16f)
        status.setPadding(0, 28, 0, 18)
        page.addView(status)

        val scan = Button(this).apply {
            text = "Scan local seeds"
            setOnClickListener { refreshSeeds() }
        }
        page.addView(scan)

        val sample = Button(this).apply {
            text = "Install example seed"
            setOnClickListener {
                val result = driver.installExampleSeed()
                status.text = result
                refreshSeeds()
            }
        }
        page.addView(sample)

        page.addView(heading("LOCAL SEED REGISTRY", 16f).apply {
            setPadding(0, 26, 0, 8)
        })
        seedList = heading("No seeds discovered.", 14f)
        page.addView(seedList)

        page.addView(heading(
            "Safety: seeds are manifests and capability declarations only. " +
            "This build does not execute downloaded code.",
            12f
        ).apply { setPadding(0, 28, 0, 0) })

        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)
    }

    private fun refreshSeeds() {
        val seeds = driver.scan()
        status.text = "Seed Driver: ready · ${seeds.size} valid seed(s)"
        seedList.text = if (seeds.isEmpty()) {
            "No valid seeds found.\n\nUse “Install example seed” to create a local test seed."
        } else {
            seeds.joinToString("\n\n") {
                "${it.name} (${it.id})\nVersion: ${it.version}\nCapabilities: ${it.capabilities.joinToString()}"
            }
        }
    }
}
