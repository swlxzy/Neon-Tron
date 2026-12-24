package com.neontron.game

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class TronGameView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var gameThread: Thread? = null
    @Volatile
    private var running = false
    private val stateLock = Any()

    // Ekran ve yatay (landscape) arena boyutları
    private var viewW = 2200f
    private var viewH = 1080f
    private var leftPanelW = 420f
    private var rightPanelW = 260f
    private var arenaRect = RectF()
    private var cellSize = 18f

    // Oyun ayarları
    private var selectedPlayerCount = 4 // 2..8 arası (1 Sen + 1..7 Bot)
    private var selectedDifficulty = Difficulty.HARD
    private var config = ArenaConfig.forPlayerCount(selectedPlayerCount)
    private var gameState = GameState.MENU

    // Oyun verisi
    private var grid = IntArray(config.cols * config.rows)
    private val bikes = ArrayList<Bike>(8)
    private val particles = ArrayList<Particle>(120)
    private val ai = TronAI(config.cols, config.rows)

    // İstatistikler
    private var totalRounds = 0
    private var playerWins = 0
    private var lastResultText = ""
    private var lastResultColor = Color.WHITE
    private var lastPlacement = 1

    // Zamanlayıcılar
    private var lastFrameTime = 0L
    private var tickAccumulator = 0L
    private var countdownRemaining = 0L
    private var shakeIntensity = 0f

    // Performans için iz katmanı (her karede baştan çizmez, sadece yeni kareyi boyar!)
    private var trailBitmap: Bitmap? = null
    private var trailCanvas: Canvas? = null

    // Dokunmatik D-pad / Joystick (sol başparmak alanı)
    private var dpadCenterX = 0f
    private var dpadCenterY = 0f
    private var dpadRadius = 170f
    private var activeDpadDir: Direction? = null
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var isSwiping = false

    // Butonlar
    private val playerCountButtons = ArrayList<Pair<Int, RectF>>(7)
    private val diffButtons = ArrayList<Pair<Difficulty, RectF>>(3)
    private val playButtonRect = RectF()
    private val retryButtonRect = RectF()
    private val menuButtonRect = RectF()
    private val inGameMenuRect = RectF()

    // Boya araçları (zero-GC)
    private val bgPaint = Paint().apply { color = Color.parseColor("#060913") }
    private val arenaBgPaint = Paint().apply { color = Color.parseColor("#080D1C") }
    private val gridLinePaint = Paint().apply {
        color = Color.parseColor("#11223E")
        strokeWidth = 1f
        isAntiAlias = false
    }
    private val borderGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4400F0FF")
        style = Paint.Style.STROKE
        strokeWidth = 9f
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F0FF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val trailGlowPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val trailCorePaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val headGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val headCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val btnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val dpadArrowPath = Path()

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        resumeGame()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(stateLock) {
            viewW = width.toFloat()
            viewH = height.toFloat()
            calculateLayout()
            if (gameState == GameState.PLAYING || gameState == GameState.COUNTDOWN || gameState == GameState.GAME_OVER) {
                rebuildTrailBitmap()
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pauseGame()
    }

    fun resumeGame() {
        if (running) return
        running = true
        lastFrameTime = SystemClock.uptimeMillis()
        gameThread = Thread(this, "NeonTronLoop").apply { start() }
    }

    fun pauseGame() {
        running = false
        val t = gameThread
        gameThread = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
            }
        }
    }

    override fun run() {
        while (running) {
            val now = SystemClock.uptimeMillis()
            val dtMs = (now - lastFrameTime).coerceIn(1L, 50L)
            lastFrameTime = now

            synchronized(stateLock) {
                update(dtMs)
            }

            drawFrame()

            val elapsed = SystemClock.uptimeMillis() - now
            val sleepMs = (16L - elapsed).coerceAtLeast(2L) // Sabit 60 FPS
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun calculateLayout() {
        // Yatay (Landscape) düzen: Solda Joystick/D-pad, Ortada geniş Arena, Sağda HUD
        leftPanelW = (viewW * 0.21f).coerceIn(280f, 470f)
        rightPanelW = (viewW * 0.13f).coerceIn(170f, 290f)

        val padY = (viewH * 0.045f).coerceIn(22f, 52f)
        val availW = (viewW - leftPanelW - rightPanelW - 36f).coerceAtLeast(200f)
        val availH = (viewH - padY * 2f).coerceAtLeast(160f)

        cellSize = min(availW / config.cols.toFloat(), availH / config.rows.toFloat())
        val arenaW = cellSize * config.cols
        val arenaH = cellSize * config.rows
        val left = leftPanelW + (availW - arenaW) / 2f + 12f
        val top = padY + (availH - arenaH) / 2f
        arenaRect.set(left, top, left + arenaW, top + arenaH)

        // Sol alt başparmak joystick konumu
        dpadCenterX = leftPanelW * 0.50f
        dpadCenterY = viewH * 0.56f
        dpadRadius = (min(leftPanelW * 0.42f, viewH * 0.28f)).coerceIn(105f, 195f)

        // Sağ paneldeki mini MENÜ butonu
        val menuPad = 24f
        val mLeft = viewW - rightPanelW + menuPad
        val mRight = viewW - menuPad
        val mBottom = viewH - 36f
        val mTop = mBottom - (viewH * 0.095f).coerceIn(64f, 100f)
        inGameMenuRect.set(mLeft, mTop, mRight, mBottom)

        calculateMenuButtons()
    }

    private fun calculateMenuButtons() {
        val marginX = viewW * 0.07f
        val contentW = viewW - marginX * 2f

        // Oyuncu sayısı butonları (2..8) - tek yatay satır
        playerCountButtons.clear()
        val countBtnGap = 14f
        val countBtnW = (contentW - countBtnGap * 6f) / 7f
        val countY = viewH * 0.39f
        val countH = (viewH * 0.125f).coerceIn(70f, 128f)
        for (i in 0..6) {
            val left = marginX + i * (countBtnW + countBtnGap)
            playerCountButtons.add((i + 2) to RectF(left, countY, left + countBtnW, countY + countH))
        }

        // Alt satır: Solda zorluk seçimleri, Sağda büyük OYNA butonu
        val rowY = viewH * 0.65f
        val rowH = (viewH * 0.145f).coerceIn(82f, 140f)

        val diffAreaW = contentW * 0.60f
        val diffGap = 14f
        val diffW = (diffAreaW - diffGap * 2f) / 3f
        diffButtons.clear()
        Difficulty.values().forEachIndexed { idx, diff ->
            val left = marginX + idx * (diffW + diffGap)
            diffButtons.add(diff to RectF(left, rowY, left + diffW, rowY + rowH))
        }

        val playLeft = marginX + diffAreaW + contentW * 0.04f
        playButtonRect.set(playLeft, rowY, viewW - marginX, rowY + rowH)

        // Game Over butonları
        val endBtnW = (viewW * 0.22f).coerceIn(220f, 360f)
        val endBtnH = (viewH * 0.115f).coerceIn(74f, 118f)
        val endGap = 36f
        val endTop = viewH * 0.57f
        val totalW = endBtnW * 2f + endGap
        val startX = (viewW - totalW) / 2f
        retryButtonRect.set(startX, endTop, startX + endBtnW, endTop + endBtnH)
        menuButtonRect.set(startX + endBtnW + endGap, endTop, startX + totalW, endTop + endBtnH)
    }

    private fun startNewMatch() {
        config = ArenaConfig.forPlayerCount(selectedPlayerCount)
        grid = IntArray(config.cols * config.rows)
        ai.resize(config.cols, config.rows)
        bikes.clear()
        particles.clear()
        activeDpadDir = null
        shakeIntensity = 0f
        tickAccumulator = 0L
        countdownRemaining = 1600L

        calculateLayout()
        spawnBikes(selectedPlayerCount)
        rebuildTrailBitmap()
        gameState = GameState.COUNTDOWN
    }

    private fun spawnBikes(count: Int) {
        val c = config.cols
        val r = config.rows
        val padX = (c * 0.12f).toInt().coerceAtLeast(5)
        val padY = (r * 0.16f).toInt().coerceAtLeast(4)
        val midX = c / 2
        val midY = r / 2

        val spawns = when (count) {
            2 -> listOf(
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, midY, Direction.LEFT)
            )
            3 -> listOf(
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, padY, Direction.LEFT),
                Triple(c - padX, r - padY, Direction.LEFT)
            )
            4 -> listOf(
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, midY, Direction.LEFT),
                Triple(midX, padY, Direction.DOWN),
                Triple(midX, r - padY, Direction.UP)
            )
            5 -> listOf(
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, padY, Direction.LEFT),
                Triple(c - padX, r - padY, Direction.LEFT),
                Triple(midX, padY, Direction.DOWN),
                Triple(midX, r - padY, Direction.UP)
            )
            6 -> listOf(
                Triple(padX, r / 3, Direction.RIGHT),
                Triple(c - padX, r / 3, Direction.LEFT),
                Triple(padX, (r * 2) / 3, Direction.RIGHT),
                Triple(c - padX, (r * 2) / 3, Direction.LEFT),
                Triple(midX, padY, Direction.DOWN),
                Triple(midX, r - padY, Direction.UP)
            )
            7 -> listOf(
                Triple(padX, r / 3, Direction.RIGHT),
                Triple(c - padX, r / 3, Direction.LEFT),
                Triple(padX, (r * 2) / 3, Direction.RIGHT),
                Triple(c - padX, (r * 2) / 3, Direction.LEFT),
                Triple(c / 3, padY, Direction.DOWN),
                Triple((c * 2) / 3, padY, Direction.DOWN),
                Triple(midX, r - padY, Direction.UP)
            )
            else -> listOf(
                Triple(padX, r / 3, Direction.RIGHT),
                Triple(padX, (r * 2) / 3, Direction.RIGHT),
                Triple(c - padX, r / 3, Direction.LEFT),
                Triple(c - padX, (r * 2) / 3, Direction.LEFT),
                Triple(c / 3, padY, Direction.DOWN),
                Triple((c * 2) / 3, padY, Direction.DOWN),
                Triple(c / 3, r - padY, Direction.UP),
                Triple((c * 2) / 3, r - padY, Direction.UP)
            )
        }

        for (i in 0 until count) {
            val (sx, sy, dir) = spawns[i]
            val bike = Bike(
                id = i + 1,
                isPlayer = (i == 0),
                color = BikePalette.colors[i],
                glowColor = BikePalette.glowColors[i],
                name = BikePalette.names[i],
                x = sx.coerceIn(2, c - 3),
                y = sy.coerceIn(2, r - 3),
                dir = dir
            )
            bikes.add(bike)
            grid[bike.y * config.cols + bike.x] = bike.id
        }
    }

    private fun rebuildTrailBitmap() {
        val w = arenaRect.width().toInt().coerceAtLeast(1)
        val h = arenaRect.height().toInt().coerceAtLeast(1)
        if (trailBitmap == null || trailBitmap!!.width != w || trailBitmap!!.height != h || trailBitmap!!.isRecycled) {
            try {
                trailBitmap?.recycle()
            } catch (_: Throwable) {
            }
            trailBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            trailCanvas = Canvas(trailBitmap!!)
        }
        val tc = trailCanvas ?: return
        tc.drawColor(Color.parseColor("#080D1C"))

        for (x in 0..config.cols) {
            val px = x * cellSize
            tc.drawLine(px, 0f, px, h.toFloat(), gridLinePaint)
        }
        for (y in 0..config.rows) {
            val py = y * cellSize
            tc.drawLine(0f, py, w.toFloat(), py, gridLinePaint)
        }

        for (y in 0 until config.rows) {
            for (x in 0 until config.cols) {
                val id = grid[y * config.cols + x]
                if (id > 0 && id <= BikePalette.colors.size) {
                    paintTrailCellOnBitmap(tc, x, y, BikePalette.colors[id - 1], BikePalette.glowColors[id - 1])
                }
            }
        }
    }

    private fun paintTrailCellOnBitmap(tc: Canvas, gx: Int, gy: Int, coreColor: Int, glowColor: Int) {
        val left = gx * cellSize
        val top = gy * cellSize
        trailGlowPaint.color = glowColor
        tc.drawRect(left - 0.5f, top - 0.5f, left + cellSize + 0.5f, top + cellSize + 0.5f, trailGlowPaint)

        val inset = cellSize * 0.16f
        trailCorePaint.color = coreColor
        tc.drawRect(left + inset, top + inset, left + cellSize - inset, top + cellSize - inset, trailCorePaint)
    }

    private fun update(dtMs: Long) {
        val dtSec = dtMs / 1000f
        var pIdx = particles.size - 1
        while (pIdx >= 0) {
            val p = particles[pIdx]
            p.x += p.vx * dtSec
            p.y += p.vy * dtSec
            p.vx *= 0.94f
            p.vy *= 0.94f
            p.life -= dtSec
            if (p.life <= 0f) {
                particles.removeAt(pIdx)
            }
            pIdx--
        }

        if (shakeIntensity > 0f) {
            shakeIntensity = (shakeIntensity - dtSec * 38f).coerceAtLeast(0f)
        }

        if (gameState == GameState.COUNTDOWN) {
            countdownRemaining -= dtMs
            if (countdownRemaining <= 0L) {
                gameState = GameState.PLAYING
                tickAccumulator = 0L
            }
            return
        }

        if (gameState != GameState.PLAYING) return

        tickAccumulator += dtMs
        val tickMs = config.tickMs
        if (tickAccumulator >= tickMs) {
            tickAccumulator -= tickMs
            stepSimulation()
        }
    }

    private fun stepSimulation() {
        val aliveBefore = bikes.count { it.alive }
        val tc = trailCanvas

        for (bike in bikes) {
            if (!bike.alive) continue
            if (bike.isPlayer) {
                bike.consumeDirection()
            } else {
                val chosen = ai.chooseDirection(bike, grid, bikes, selectedDifficulty)
                bike.dir = chosen
            }
        }

        val nextX = IntArray(bikes.size)
        val nextY = IntArray(bikes.size)
        val crashed = BooleanArray(bikes.size)

        for (i in bikes.indices) {
            val b = bikes[i]
            if (!b.alive) continue
            nextX[i] = b.x + b.dir.dx
            nextY[i] = b.y + b.dir.dy

            if (nextX[i] < 0 || nextX[i] >= config.cols || nextY[i] < 0 || nextY[i] >= config.rows) {
                crashed[i] = true
            } else if (grid[nextY[i] * config.cols + nextX[i]] != 0) {
                crashed[i] = true
            }
        }

        for (i in bikes.indices) {
            if (!bikes[i].alive || crashed[i]) continue
            for (j in i + 1 until bikes.size) {
                if (!bikes[j].alive || crashed[j]) continue
                if (nextX[i] == nextX[j] && nextY[i] == nextY[j]) {
                    crashed[i] = true
                    crashed[j] = true
                }
            }
        }

        for (i in bikes.indices) {
            val b = bikes[i]
            if (!b.alive) continue
            if (crashed[i]) {
                b.alive = false
                spawnExplosion(b.x, b.y, b.color)
                shakeIntensity = if (b.isPlayer) 18f else 9f
                if (b.isPlayer) {
                    lastPlacement = aliveBefore
                }
            } else {
                b.x = nextX[i]
                b.y = nextY[i]
                grid[b.y * config.cols + b.x] = b.id
                if (tc != null) {
                    paintTrailCellOnBitmap(tc, b.x, b.y, b.color, b.glowColor)
                }
            }
        }

        val player = bikes.firstOrNull { it.isPlayer }
        val aliveAfter = bikes.count { it.alive }

        if (player != null && !player.alive) {
            finishMatch(won = false)
        } else if (aliveAfter <= 1 && player != null && player.alive) {
            lastPlacement = 1
            finishMatch(won = true)
        }
    }

    private fun finishMatch(won: Boolean) {
        totalRounds++
        if (won) {
            playerWins++
            lastResultText = "KAZANDIN!"
            lastResultColor = Color.parseColor("#00F0FF")
        } else {
            lastResultText = "ELENDİN (${lastPlacement}. / $selectedPlayerCount)"
            lastResultColor = Color.parseColor("#FF2E63")
        }
        gameState = GameState.GAME_OVER
        activeDpadDir = null
    }

    private fun spawnExplosion(gx: Int, gy: Int, color: Int) {
        val cx = arenaRect.left + (gx + 0.5f) * cellSize
        val cy = arenaRect.top + (gy + 0.5f) * cellSize
        for (i in 0 until 24) {
            val angle = Random.nextFloat() * (Math.PI.toFloat() * 2f)
            val speed = 80f + Random.nextFloat() * 340f
            val life = 0.25f + Random.nextFloat() * 0.45f
            particles.add(
                Particle(
                    x = cx,
                    y = cy,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 4f + Random.nextFloat() * 7f,
                    color = color
                )
            )
        }
    }

    private fun drawFrame() {
        val sh = holder ?: return
        if (!sh.surface.isValid) return
        val canvas = try {
            sh.lockCanvas()
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            synchronized(stateLock) {
                canvas.drawRect(0f, 0f, viewW, viewH, bgPaint)

                if (gameState == GameState.MENU) {
                    drawMenu(canvas)
                    return
                }

                // Arena + Efektler
                canvas.save()
                if (shakeIntensity > 0f) {
                    val sx = (Random.nextFloat() - 0.5f) * shakeIntensity
                    val sy = (Random.nextFloat() - 0.5f) * shakeIntensity
                    canvas.translate(sx, sy)
                }

                drawArena(canvas)
                drawBikes(canvas)
                drawParticles(canvas)
                canvas.restore()

                // Sol panel: Joystick/D-pad
                drawDpad(canvas)

                // Sağ panel: HUD + Mini Menü
                drawRightHud(canvas)

                if (gameState == GameState.COUNTDOWN) {
                    drawCountdownOverlay(canvas)
                } else if (gameState == GameState.GAME_OVER) {
                    drawGameOverOverlay(canvas)
                }
            }
        } catch (_: Throwable) {
            // Yüzey anlık olarak kapandıysa uygulamayı düşürme
        } finally {
            try {
                if (sh.surface.isValid) {
                    sh.unlockCanvasAndPost(canvas)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun drawRightHud(canvas: Canvas) {
        val aliveCount = bikes.count { it.alive }
        val cx = viewW - rightPanelW / 2f
        val titleSize = (rightPanelW * 0.11f).coerceIn(18f, 28f)
        val valSize = (rightPanelW * 0.18f).coerceIn(28f, 48f)

        // KALAN
        subTextPaint.textSize = titleSize
        subTextPaint.color = Color.parseColor("#64748B")
        canvas.drawText("KALAN", cx, viewH * 0.17f, subTextPaint)
        textPaint.textSize = valSize
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("$aliveCount/$selectedPlayerCount", cx, viewH * 0.25f, textPaint)

        // ZORLUK
        subTextPaint.textSize = titleSize
        canvas.drawText("MOD", cx, viewH * 0.40f, subTextPaint)
        textPaint.textSize = (valSize * 0.78f)
        textPaint.color = when (selectedDifficulty) {
            Difficulty.EASY -> Color.parseColor("#39FF14")
            Difficulty.MEDIUM -> Color.parseColor("#FF9900")
            Difficulty.HARD -> Color.parseColor("#FF2E63")
        }
        canvas.drawText(selectedDifficulty.label, cx, viewH * 0.475f, textPaint)

        // SKOR
        subTextPaint.textSize = titleSize
        canvas.drawText("GALİBİYET", cx, viewH * 0.62f, subTextPaint)
        textPaint.textSize = valSize
        textPaint.color = Color.parseColor("#39FF14")
        canvas.drawText("$playerWins/$totalRounds", cx, viewH * 0.70f, textPaint)

        // MENÜ butonu
        btnBgPaint.color = Color.parseColor("#0D1528")
        btnStrokePaint.color = Color.parseColor("#334155")
        btnStrokePaint.strokeWidth = 3f
        canvas.drawRoundRect(inGameMenuRect, 16f, 16f, btnBgPaint)
        canvas.drawRoundRect(inGameMenuRect, 16f, 16f, btnStrokePaint)
        textPaint.textSize = (inGameMenuRect.height() * 0.36f).coerceIn(20f, 32f)
        textPaint.color = Color.parseColor("#CBD5E1")
        canvas.drawText("MENÜ", inGameMenuRect.centerX(), inGameMenuRect.centerY() + textPaint.textSize * 0.34f, textPaint)
    }

    private fun drawArena(canvas: Canvas) {
        canvas.drawRect(arenaRect, arenaBgPaint)
        trailBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                canvas.drawBitmap(bmp, arenaRect.left, arenaRect.top, null)
            }
        }
        canvas.drawRect(arenaRect, borderGlowPaint)
        canvas.drawRect(arenaRect, borderPaint)
    }

    private fun drawBikes(canvas: Canvas) {
        val headRadius = (cellSize * 0.72f).coerceAtLeast(5f)
        val coreRadius = (cellSize * 0.36f).coerceAtLeast(2.5f)
        for (b in bikes) {
            if (!b.alive) continue
            val cx = arenaRect.left + (b.x + 0.5f) * cellSize
            val cy = arenaRect.top + (b.y + 0.5f) * cellSize
            headGlowPaint.color = b.glowColor
            canvas.drawCircle(cx, cy, headRadius * 1.45f, headGlowPaint)
            headGlowPaint.color = b.color
            canvas.drawCircle(cx, cy, headRadius * 0.85f, headGlowPaint)
            canvas.drawCircle(cx, cy, coreRadius, headCorePaint)
        }
    }

    private fun drawParticles(canvas: Canvas) {
        for (p in particles) {
            val alpha = ((p.life / p.maxLife).coerceIn(0f, 1f) * 255).toInt()
            particlePaint.color = p.color
            particlePaint.alpha = alpha
            canvas.drawCircle(p.x, p.y, p.size * (p.life / p.maxLife), particlePaint)
        }
    }

    private fun drawDpad(canvas: Canvas) {
        val cx = dpadCenterX
        val cy = dpadCenterY
        val r = dpadRadius

        btnBgPaint.color = Color.parseColor("#111B33")
        canvas.drawCircle(cx, cy, r, btnBgPaint)
        btnStrokePaint.color = Color.parseColor("#334155")
        btnStrokePaint.strokeWidth = 4f
        canvas.drawCircle(cx, cy, r, btnStrokePaint)

        val arrowOffset = r * 0.56f
        val arrowSize = r * 0.24f

        drawDirectionTriangle(canvas, cx, cy - arrowOffset, arrowSize, Direction.UP)
        drawDirectionTriangle(canvas, cx, cy + arrowOffset, arrowSize, Direction.DOWN)
        drawDirectionTriangle(canvas, cx - arrowOffset, cy, arrowSize, Direction.LEFT)
        drawDirectionTriangle(canvas, cx + arrowOffset, cy, arrowSize, Direction.RIGHT)

        val knobOffset = r * 0.20f
        val kx = cx + (activeDpadDir?.dx ?: 0) * knobOffset
        val ky = cy + (activeDpadDir?.dy ?: 0) * knobOffset
        btnBgPaint.color = if (activeDpadDir != null) Color.parseColor("#00F0FF") else Color.parseColor("#1E293B")
        canvas.drawCircle(kx, ky, r * 0.23f, btnBgPaint)
        btnStrokePaint.color = Color.parseColor("#00F0FF")
        btnStrokePaint.strokeWidth = 3f
        canvas.drawCircle(kx, ky, r * 0.23f, btnStrokePaint)

        subTextPaint.textSize = (leftPanelW * 0.055f).coerceIn(18f, 26f)
        subTextPaint.color = Color.parseColor("#475569")
        canvas.drawText("YÖN", cx, cy - r - 24f, subTextPaint)
    }

    private fun drawDirectionTriangle(
        canvas: Canvas,
        x: Float,
        y: Float,
        size: Float,
        dir: Direction
    ) {
        val isActive = (activeDpadDir == dir)
        dpadArrowPath.reset()
        when (dir) {
            Direction.UP -> {
                dpadArrowPath.moveTo(x, y - size)
                dpadArrowPath.lineTo(x - size * 0.9f, y + size * 0.65f)
                dpadArrowPath.lineTo(x + size * 0.9f, y + size * 0.65f)
            }
            Direction.DOWN -> {
                dpadArrowPath.moveTo(x, y + size)
                dpadArrowPath.lineTo(x - size * 0.9f, y - size * 0.65f)
                dpadArrowPath.lineTo(x + size * 0.9f, y - size * 0.65f)
            }
            Direction.LEFT -> {
                dpadArrowPath.moveTo(x - size, y)
                dpadArrowPath.lineTo(x + size * 0.65f, y - size * 0.9f)
                dpadArrowPath.lineTo(x + size * 0.65f, y + size * 0.9f)
            }
            Direction.RIGHT -> {
                dpadArrowPath.moveTo(x + size, y)
                dpadArrowPath.lineTo(x - size * 0.65f, y - size * 0.9f)
                dpadArrowPath.lineTo(x - size * 0.65f, y + size * 0.9f)
            }
        }
        dpadArrowPath.close()

        btnBgPaint.color = if (isActive) Color.parseColor("#00F0FF") else Color.parseColor("#253659")
        canvas.drawPath(dpadArrowPath, btnBgPaint)
        btnStrokePaint.color = if (isActive) Color.WHITE else Color.parseColor("#5500F0FF")
        btnStrokePaint.strokeWidth = 2.5f
        canvas.drawPath(dpadArrowPath, btnStrokePaint)
    }

    private fun drawCountdownOverlay(canvas: Canvas) {
        val number = ((countdownRemaining / 520L) + 1L).coerceIn(1L, 3L)
        textPaint.textSize = (arenaRect.height() * 0.34f).coerceIn(80f, 200f)
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("$number", arenaRect.centerX(), arenaRect.centerY() + textPaint.textSize * 0.34f, textPaint)
    }

    private fun drawMenu(canvas: Canvas) {
        val step = (viewH / 10f).coerceAtLeast(50f)
        var x = 0f
        while (x < viewW) {
            canvas.drawLine(x, 0f, x, viewH, gridLinePaint)
            x += step
        }
        var y = 0f
        while (y < viewH) {
            canvas.drawLine(0f, y, viewW, y, gridLinePaint)
            y += step
        }

        // Başlık
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = (viewH * 0.135f).coerceIn(64f, 140f)
        textPaint.color = Color.parseColor("#4400F0FF")
        canvas.drawText("NEON TRON", viewW / 2f + 4f, viewH * 0.21f + 4f, textPaint)
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("NEON TRON", viewW / 2f, viewH * 0.21f, textPaint)

        subTextPaint.textSize = (viewH * 0.036f).coerceIn(22f, 36f)
        subTextPaint.color = Color.parseColor("#94A3B8")
        canvas.drawText("2D OFFLINE ARENA", viewW / 2f, viewH * 0.27f, subTextPaint)

        // Motor sayısı seçimi
        val previewCfg = ArenaConfig.forPlayerCount(selectedPlayerCount)
        subTextPaint.color = Color.parseColor("#E2E8F0")
        subTextPaint.textSize = (viewH * 0.036f).coerceIn(22f, 36f)
        canvas.drawText(
            "MOTOR SAYISI: $selectedPlayerCount (${selectedPlayerCount - 1} BOT)  •  ${previewCfg.cols}×${previewCfg.rows}",
            viewW / 2f,
            viewH * 0.36f,
            subTextPaint
        )

        for ((count, rect) in playerCountButtons) {
            val selected = (count == selectedPlayerCount)
            btnBgPaint.color = if (selected) Color.parseColor("#13334C") else Color.parseColor("#0D1528")
            btnStrokePaint.color = if (selected) Color.parseColor("#00F0FF") else Color.parseColor("#334155")
            btnStrokePaint.strokeWidth = if (selected) 5f else 2.5f
            canvas.drawRoundRect(rect, 18f, 18f, btnBgPaint)
            canvas.drawRoundRect(rect, 18f, 18f, btnStrokePaint)

            textPaint.textSize = (rect.height() * 0.44f).coerceIn(28f, 52f)
            textPaint.color = if (selected) Color.parseColor("#00F0FF") else Color.parseColor("#CBD5E1")
            canvas.drawText("$count", rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
        }

        // Alt sol başlık: Zorluk
        val diffLeft = diffButtons.first().second.left
        val diffRight = diffButtons.last().second.right
        subTextPaint.color = Color.parseColor("#E2E8F0")
        subTextPaint.textSize = (viewH * 0.035f).coerceIn(22f, 34f)
        canvas.drawText("YAPAY ZEKA ZORLUĞU", (diffLeft + diffRight) / 2f, viewH * 0.62f, subTextPaint)

        for ((diff, rect) in diffButtons) {
            val selected = (diff == selectedDifficulty)
            val accent = when (diff) {
                Difficulty.EASY -> Color.parseColor("#39FF14")
                Difficulty.MEDIUM -> Color.parseColor("#FF9900")
                Difficulty.HARD -> Color.parseColor("#FF2E63")
            }
            btnBgPaint.color = if (selected) Color.parseColor("#1C152B") else Color.parseColor("#0D1528")
            btnStrokePaint.color = if (selected) accent else Color.parseColor("#334155")
            btnStrokePaint.strokeWidth = if (selected) 5f else 2.5f
            canvas.drawRoundRect(rect, 20f, 20f, btnBgPaint)
            canvas.drawRoundRect(rect, 20f, 20f, btnStrokePaint)

            textPaint.textSize = (rect.height() * 0.34f).coerceIn(24f, 44f)
            textPaint.color = if (selected) accent else Color.parseColor("#CBD5E1")
            canvas.drawText(diff.label, rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
        }

        // OYNA butonu
        btnBgPaint.color = Color.parseColor("#00F0FF")
        canvas.drawRoundRect(playButtonRect, 26f, 26f, btnBgPaint)
        textPaint.textSize = (playButtonRect.height() * 0.44f).coerceIn(36f, 64f)
        textPaint.color = Color.parseColor("#060913")
        canvas.drawText("OYNA", playButtonRect.centerX(), playButtonRect.centerY() + textPaint.textSize * 0.35f, textPaint)

        subTextPaint.color = Color.parseColor("#64748B")
        subTextPaint.textSize = (viewH * 0.030f).coerceIn(18f, 28f)
        canvas.drawText("Soldaki joystick veya arenada kaydırarak oyna", viewW / 2f, viewH * 0.90f, subTextPaint)
    }

    private fun drawGameOverOverlay(canvas: Canvas) {
        btnBgPaint.color = Color.parseColor("#CC060913")
        canvas.drawRect(0f, 0f, viewW, viewH, btnBgPaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = (viewH * 0.10f).coerceIn(48f, 100f)
        textPaint.color = lastResultColor
        canvas.drawText(lastResultText, viewW / 2f, viewH * 0.40f, textPaint)

        subTextPaint.textSize = (viewH * 0.042f).coerceIn(24f, 42f)
        subTextPaint.color = Color.parseColor("#E2E8F0")
        canvas.drawText(
            "Galibiyet: $playerWins / $totalRounds   •   Zorluk: ${selectedDifficulty.label}",
            viewW / 2f,
            viewH * 0.49f,
            subTextPaint
        )

        btnBgPaint.color = Color.parseColor("#00F0FF")
        canvas.drawRoundRect(retryButtonRect, 22f, 22f, btnBgPaint)
        textPaint.textSize = (retryButtonRect.height() * 0.38f).coerceIn(26f, 46f)
        textPaint.color = Color.parseColor("#060913")
        canvas.drawText("TEKRAR", retryButtonRect.centerX(), retryButtonRect.centerY() + textPaint.textSize * 0.35f, textPaint)

        btnBgPaint.color = Color.parseColor("#0D1528")
        btnStrokePaint.color = Color.parseColor("#00F0FF")
        btnStrokePaint.strokeWidth = 4f
        canvas.drawRoundRect(menuButtonRect, 22f, 22f, btnBgPaint)
        canvas.drawRoundRect(menuButtonRect, 22f, 22f, btnStrokePaint)
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("MENÜ", menuButtonRect.centerX(), menuButtonRect.centerY() + textPaint.textSize * 0.35f, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        synchronized(stateLock) {
            when (gameState) {
                GameState.MENU -> {
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        for ((count, rect) in playerCountButtons) {
                            if (rect.contains(x, y)) {
                                selectedPlayerCount = count
                                return true
                            }
                        }
                        for ((diff, rect) in diffButtons) {
                            if (rect.contains(x, y)) {
                                selectedDifficulty = diff
                                return true
                            }
                        }
                        if (playButtonRect.contains(x, y)) {
                            startNewMatch()
                            return true
                        }
                    }
                }

                GameState.GAME_OVER -> {
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        if (retryButtonRect.contains(x, y)) {
                            startNewMatch()
                            return true
                        }
                        if (menuButtonRect.contains(x, y)) {
                            gameState = GameState.MENU
                            return true
                        }
                    }
                }

                GameState.COUNTDOWN, GameState.PLAYING -> {
                    if (event.action == MotionEvent.ACTION_DOWN && inGameMenuRect.contains(x, y)) {
                        gameState = GameState.MENU
                        return true
                    }
                    handleGameplayTouch(event, x, y)
                }
            }
        }
        return true
    }

    private fun handleGameplayTouch(event: MotionEvent, x: Float, y: Float) {
        val player = bikes.firstOrNull { it.isPlayer && it.alive } ?: return

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                if (x <= leftPanelW + 40f) {
                    isSwiping = false
                    updateDpadDirection(x, y, player)
                } else {
                    isSwiping = true
                    swipeStartX = x
                    swipeStartY = y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isSwiping && x <= leftPanelW + 100f) {
                    updateDpadDirection(x, y, player)
                } else if (isSwiping) {
                    val dx = x - swipeStartX
                    val dy = y - swipeStartY
                    val threshold = 44f
                    if (abs(dx) > threshold || abs(dy) > threshold) {
                        val dir = if (abs(dx) > abs(dy)) {
                            if (dx > 0) Direction.RIGHT else Direction.LEFT
                        } else {
                            if (dy > 0) Direction.DOWN else Direction.UP
                        }
                        player.queueDirection(dir)
                        activeDpadDir = dir
                        swipeStartX = x
                        swipeStartY = y
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeDpadDir = null
                isSwiping = false
            }
        }
    }

    private fun updateDpadDirection(x: Float, y: Float, player: Bike) {
        val dx = x - dpadCenterX
        val dy = y - dpadCenterY
        if (abs(dx) < 16f && abs(dy) < 16f) return
        val dir = if (abs(dx) > abs(dy)) {
            if (dx > 0) Direction.RIGHT else Direction.LEFT
        } else {
            if (dy > 0) Direction.DOWN else Direction.UP
        }
        if (dir != activeDpadDir) {
            activeDpadDir = dir
            player.queueDirection(dir)
        }
    }
}
