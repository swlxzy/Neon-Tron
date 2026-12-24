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

    // Ekran ve arena boyutları
    private var viewW = 1080f
    private var viewH = 2200f
    private var hudHeight = 140f
    private var dpadAreaTop = 1600f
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

    // Dokunmatik D-pad / Joystick geometrisi
    private var dpadCenterX = 0f
    private var dpadCenterY = 0f
    private var dpadRadius = 170f
    private var activeDpadDir: Direction? = null
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var isSwiping = false

    // Menü butonları
    private val playerCountButtons = ArrayList<Pair<Int, RectF>>(7)
    private val diffButtons = ArrayList<Pair<Difficulty, RectF>>(3)
    private val playButtonRect = RectF()
    private val retryButtonRect = RectF()
    private val menuButtonRect = RectF()

    // Boya araçları (Paint nesnelerini önceden oluştur -> zero-GC)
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
        strokeWidth = 10f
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
    private val tempRect = RectF()

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        resumeGame()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(stateLock) {
            viewW = width.toFloat()
            viewH = height.toFloat()
            calculateLayout()
            if (gameState == GameState.PLAYING || gameState == GameState.COUNTDOWN) {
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
        try {
            gameThread?.join(500)
        } catch (_: InterruptedException) {
        }
        gameThread = null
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
            val sleepMs = (16L - elapsed).coerceAtLeast(2L) // Hedef: sabit 60 FPS
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun calculateLayout() {
        hudHeight = (viewH * 0.085f).coerceIn(100f, 170f)
        val controlSpace = (viewH * 0.25f).coerceIn(300f, 520f)
        dpadAreaTop = viewH - controlSpace

        val availW = viewW - 44f
        val availH = dpadAreaTop - hudHeight - 28f

        cellSize = min(availW / config.cols.toFloat(), availH / config.rows.toFloat())
        val arenaW = cellSize * config.cols
        val arenaH = cellSize * config.rows
        val left = (viewW - arenaW) / 2f
        val top = hudHeight + (availH - arenaH) / 2f + 8f
        arenaRect.set(left, top, left + arenaW, top + arenaH)

        // D-pad konumu (alt orta)
        dpadCenterX = viewW / 2f
        dpadCenterY = dpadAreaTop + controlSpace * 0.50f
        dpadRadius = (min(viewW * 0.36f, controlSpace * 0.44f)).coerceIn(120f, 220f)

        calculateMenuButtons()
    }

    private fun calculateMenuButtons() {
        val marginX = viewW * 0.08f
        val contentW = viewW - marginX * 2f

        // Oyuncu sayısı butonları (2..8)
        playerCountButtons.clear()
        val countBtnGap = 12f
        val countBtnW = (contentW - countBtnGap * 6f) / 7f
        val countY = viewH * 0.43f
        val countH = (viewH * 0.068f).coerceIn(72f, 118f)
        for (i in 0..6) {
            val left = marginX + i * (countBtnW + countBtnGap)
            playerCountButtons.add((i + 2) to RectF(left, countY, left + countBtnW, countY + countH))
        }

        // Zorluk butonları (KOLAY / ORTA / ZEKİ)
        diffButtons.clear()
        val diffGap = 18f
        val diffW = (contentW - diffGap * 2f) / 3f
        val diffY = viewH * 0.59f
        val diffH = (viewH * 0.068f).coerceIn(72f, 118f)
        Difficulty.values().forEachIndexed { idx, diff ->
            val left = marginX + idx * (diffW + diffGap)
            diffButtons.add(diff to RectF(left, diffY, left + diffW, diffY + diffH))
        }

        // OYNA butonu
        val playW = contentW * 0.80f
        val playH = (viewH * 0.085f).coerceIn(96f, 145f)
        val playTop = viewH * 0.74f
        playButtonRect.set((viewW - playW) / 2f, playTop, (viewW + playW) / 2f, playTop + playH)

        // Game Over butonları
        val endBtnW = contentW * 0.46f
        val endBtnH = (viewH * 0.072f).coerceIn(82f, 125f)
        val endTop = viewH * 0.54f
        retryButtonRect.set(marginX, endTop, marginX + endBtnW, endTop + endBtnH)
        menuButtonRect.set(viewW - marginX - endBtnW, endTop, viewW - marginX, endTop + endBtnH)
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
        countdownRemaining = 1600L // Kısa geri sayım: 3..2..1

        calculateLayout()
        spawnBikes(selectedPlayerCount)
        rebuildTrailBitmap()
        gameState = GameState.COUNTDOWN
    }

    private fun spawnBikes(count: Int) {
        val c = config.cols
        val r = config.rows
        val padX = (c * 0.16f).toInt().coerceAtLeast(4)
        val padY = (r * 0.14f).toInt().coerceAtLeast(5)
        val midX = c / 2
        val midY = r / 2

        val spawns = when (count) {
            2 -> listOf(
                Triple(midX, r - padY, Direction.UP),
                Triple(midX, padY, Direction.DOWN)
            )
            3 -> listOf(
                Triple(midX, r - padY, Direction.UP),
                Triple(padX, padY, Direction.DOWN),
                Triple(c - padX, padY, Direction.DOWN)
            )
            4 -> listOf(
                Triple(midX, r - padY, Direction.UP),
                Triple(midX, padY, Direction.DOWN),
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, midY, Direction.LEFT)
            )
            5 -> listOf(
                Triple(midX, r - padY, Direction.UP),
                Triple(padX, padY, Direction.DOWN),
                Triple(c - padX, padY, Direction.DOWN),
                Triple(padX, midY + 4, Direction.RIGHT),
                Triple(c - padX, midY + 4, Direction.LEFT)
            )
            6 -> listOf(
                Triple(c / 3, r - padY, Direction.UP),
                Triple((c * 2) / 3, padY, Direction.DOWN),
                Triple(c / 3, padY, Direction.DOWN),
                Triple((c * 2) / 3, r - padY, Direction.UP),
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, midY, Direction.LEFT)
            )
            7 -> listOf(
                Triple(midX, r - padY, Direction.UP),
                Triple(padX, padY, Direction.DOWN),
                Triple(midX, padY, Direction.DOWN),
                Triple(c - padX, padY, Direction.DOWN),
                Triple(padX, midY, Direction.RIGHT),
                Triple(c - padX, midY, Direction.LEFT),
                Triple(padX, r - padY - 2, Direction.RIGHT)
            )
            else -> listOf(
                Triple(c / 3, r - padY, Direction.UP),
                Triple((c * 2) / 3, r - padY, Direction.UP),
                Triple(c / 3, padY, Direction.DOWN),
                Triple((c * 2) / 3, padY, Direction.DOWN),
                Triple(padX, r / 3, Direction.RIGHT),
                Triple(padX, (r * 2) / 3, Direction.RIGHT),
                Triple(c - padX, r / 3, Direction.LEFT),
                Triple(c - padX, (r * 2) / 3, Direction.LEFT)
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
        if (trailBitmap == null || trailBitmap!!.width != w || trailBitmap!!.height != h) {
            trailBitmap?.recycle()
            trailBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            trailCanvas = Canvas(trailBitmap!!)
        }
        val tc = trailCanvas ?: return
        tc.drawColor(Color.parseColor("#080D1C"))

        // Hafif neon ızgara çizgileri sadece bir kez çizilir
        for (x in 0..config.cols) {
            val px = x * cellSize
            tc.drawLine(px, 0f, px, h.toFloat(), gridLinePaint)
        }
        for (y in 0..config.rows) {
            val py = y * cellSize
            tc.drawLine(0f, py, w.toFloat(), py, gridLinePaint)
        }

        // Mevcut dolu hücreleri çiz (ekran dönüşünde kaybolmaması için)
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
        // Partikül güncelleme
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

        // 1. Hamle kararları (Oyuncu input buffer'dan, botlar AI'dan)
        for (bike in bikes) {
            if (!bike.alive) continue
            if (bike.isPlayer) {
                bike.consumeDirection()
            } else {
                val chosen = ai.chooseDirection(bike, grid, bikes, selectedDifficulty)
                bike.dir = chosen
            }
        }

        // 2. Hedef hücreleri hesapla
        val nextX = IntArray(bikes.size)
        val nextY = IntArray(bikes.size)
        val crashed = BooleanArray(bikes.size)

        for (i in bikes.indices) {
            val b = bikes[i]
            if (!b.alive) continue
            nextX[i] = b.x + b.dir.dx
            nextY[i] = b.y + b.dir.dy

            // Duvar veya mevcut iz çarpışması
            if (nextX[i] < 0 || nextX[i] >= config.cols || nextY[i] < 0 || nextY[i] >= config.rows) {
                crashed[i] = true
            } else if (grid[nextY[i] * config.cols + nextX[i]] != 0) {
                crashed[i] = true
            }
        }

        // 3. Aynı kareye kafa kafaya girme çarpışması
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

        // 4. Hareketi uygula ve ölenleri patlat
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

        // 5. Oyun bitiş kontrolü
        val player = bikes.firstOrNull { it.isPlayer }
        val aliveAfter = bikes.count { it.alive }

        if (player != null && !player.alive) {
            finishMatch(won = false, aliveCount = aliveAfter)
        } else if (aliveAfter <= 1 && player != null && player.alive) {
            lastPlacement = 1
            finishMatch(won = true, aliveCount = aliveAfter)
        }
    }

    private fun finishMatch(won: Boolean, aliveCount: Int) {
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
        val canvas = holder.lockCanvas() ?: return
        try {
            synchronized(stateLock) {
                canvas.drawRect(0f, 0f, viewW, viewH, bgPaint)

                if (gameState == GameState.MENU) {
                    drawMenu(canvas)
                    return
                }

                // Ekran titremesi
                canvas.save()
                if (shakeIntensity > 0f) {
                    val sx = (Random.nextFloat() - 0.5f) * shakeIntensity
                    val sy = (Random.nextFloat() - 0.5f) * shakeIntensity
                    canvas.translate(sx, sy)
                }

                drawHud(canvas)
                drawArena(canvas)
                drawBikes(canvas)
                drawParticles(canvas)
                canvas.restore()

                drawDpad(canvas)

                if (gameState == GameState.COUNTDOWN) {
                    drawCountdownOverlay(canvas)
                } else if (gameState == GameState.GAME_OVER) {
                    drawGameOverOverlay(canvas)
                }
            }
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    private fun drawHud(canvas: Canvas) {
        val aliveCount = bikes.count { it.alive }
        val cy = hudHeight * 0.58f

        textPaint.textSize = (hudHeight * 0.28f).coerceIn(26f, 44f)
        textPaint.color = Color.parseColor("#00F0FF")
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("KALAN: $aliveCount/$selectedPlayerCount", 32f, cy, textPaint)

        textPaint.color = Color.parseColor("#E2E8F0")
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(selectedDifficulty.label, viewW / 2f, cy, textPaint)

        textPaint.color = Color.parseColor("#39FF14")
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("SKOR: $playerWins/$totalRounds", viewW - 32f, cy, textPaint)

        textPaint.textAlign = Paint.Align.CENTER
    }

    private fun drawArena(canvas: Canvas) {
        canvas.drawRect(arenaRect, arenaBgPaint)
        trailBitmap?.let { bmp ->
            canvas.drawBitmap(bmp, arenaRect.left, arenaRect.top, null)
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

        // Dış çember
        btnBgPaint.color = Color.parseColor("#111B33")
        canvas.drawCircle(cx, cy, r, btnBgPaint)
        btnStrokePaint.color = Color.parseColor("#334155")
        btnStrokePaint.strokeWidth = 4f
        canvas.drawCircle(cx, cy, r, btnStrokePaint)

        // 4 yön üçgeni
        val arrowOffset = r * 0.56f
        val arrowSize = r * 0.24f

        drawDirectionTriangle(canvas, cx, cy - arrowOffset, arrowSize, Direction.UP)
        drawDirectionTriangle(canvas, cx, cy + arrowOffset, arrowSize, Direction.DOWN)
        drawDirectionTriangle(canvas, cx - arrowOffset, cy, arrowSize, Direction.LEFT)
        drawDirectionTriangle(canvas, cx + arrowOffset, cy, arrowSize, Direction.RIGHT)

        // Merkez neon düğme (aktif yöne doğru hafif kayar -> joystick hissiyatı)
        val knobOffset = r * 0.20f
        val kx = cx + (activeDpadDir?.dx ?: 0) * knobOffset
        val ky = cy + (activeDpadDir?.dy ?: 0) * knobOffset
        btnBgPaint.color = if (activeDpadDir != null) Color.parseColor("#00F0FF") else Color.parseColor("#1E293B")
        canvas.drawCircle(kx, ky, r * 0.24f, btnBgPaint)
        btnStrokePaint.color = Color.parseColor("#00F0FF")
        btnStrokePaint.strokeWidth = 3f
        canvas.drawCircle(kx, ky, r * 0.24f, btnStrokePaint)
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
        textPaint.textSize = (arenaRect.width() * 0.30f).coerceIn(90f, 210f)
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("$number", arenaRect.centerX(), arenaRect.centerY() + 40f, textPaint)
    }

    private fun drawMenu(canvas: Canvas) {
        // Arka plan neon ızgara süslemesi
        val step = (viewW / 14f).coerceAtLeast(50f)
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
        textPaint.textSize = (viewW * 0.145f).coerceIn(72f, 150f)
        textPaint.color = Color.parseColor("#4400F0FF")
        canvas.drawText("NEON TRON", viewW / 2f + 4f, viewH * 0.21f + 4f, textPaint)
        textPaint.color = Color.parseColor("#00F0FF")
        canvas.drawText("NEON TRON", viewW / 2f, viewH * 0.21f, textPaint)

        subTextPaint.textSize = (viewW * 0.038f).coerceIn(24f, 40f)
        subTextPaint.color = Color.parseColor("#94A3B8")
        canvas.drawText("2D OFFLINE ARENA", viewW / 2f, viewH * 0.265f, subTextPaint)

        // Motor sayısı seçimi
        val previewCfg = ArenaConfig.forPlayerCount(selectedPlayerCount)
        subTextPaint.color = Color.parseColor("#E2E8F0")
        subTextPaint.textSize = (viewW * 0.040f).coerceIn(26f, 42f)
        canvas.drawText(
            "MOTOR SAYISI: $selectedPlayerCount (${selectedPlayerCount - 1} BOT)  •  ${previewCfg.cols}×${previewCfg.rows}",
            viewW / 2f,
            viewH * 0.405f,
            subTextPaint
        )

        for ((count, rect) in playerCountButtons) {
            val selected = (count == selectedPlayerCount)
            btnBgPaint.color = if (selected) Color.parseColor("#13334C") else Color.parseColor("#0D1528")
            btnStrokePaint.color = if (selected) Color.parseColor("#00F0FF") else Color.parseColor("#334155")
            btnStrokePaint.strokeWidth = if (selected) 5f else 2.5f
            canvas.drawRoundRect(rect, 18f, 18f, btnBgPaint)
            canvas.drawRoundRect(rect, 18f, 18f, btnStrokePaint)

            textPaint.textSize = (rect.height() * 0.42f).coerceIn(28f, 48f)
            textPaint.color = if (selected) Color.parseColor("#00F0FF") else Color.parseColor("#CBD5E1")
            canvas.drawText("$count", rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
        }

        // Zorluk seçimi
        subTextPaint.color = Color.parseColor("#E2E8F0")
        subTextPaint.textSize = (viewW * 0.040f).coerceIn(26f, 42f)
        canvas.drawText("YAPAY ZEKA ZORLUĞU", viewW / 2f, viewH * 0.565f, subTextPaint)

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

            textPaint.textSize = (rect.height() * 0.36f).coerceIn(26f, 42f)
            textPaint.color = if (selected) accent else Color.parseColor("#CBD5E1")
            canvas.drawText(diff.label, rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
        }

        // OYNA butonu
        btnBgPaint.color = Color.parseColor("#00F0FF")
        canvas.drawRoundRect(playButtonRect, 28f, 28f, btnBgPaint)
        textPaint.textSize = (playButtonRect.height() * 0.44f).coerceIn(38f, 64f)
        textPaint.color = Color.parseColor("#060913")
        canvas.drawText("OYNA", playButtonRect.centerX(), playButtonRect.centerY() + textPaint.textSize * 0.35f, textPaint)

        // Alt bilgi
        subTextPaint.color = Color.parseColor("#64748B")
        subTextPaint.textSize = (viewW * 0.032f).coerceIn(20f, 32f)
        canvas.drawText("Alttaki yön tuşları veya ekranda kaydırarak oyna", viewW / 2f, viewH * 0.90f, subTextPaint)
    }

    private fun drawGameOverOverlay(canvas: Canvas) {
        // Yarı saydam koyu örtü
        btnBgPaint.color = Color.parseColor("#CC060913")
        canvas.drawRect(0f, 0f, viewW, viewH, btnBgPaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = (viewW * 0.095f).coerceIn(48f, 100f)
        textPaint.color = lastResultColor
        canvas.drawText(lastResultText, viewW / 2f, viewH * 0.43f, textPaint)

        subTextPaint.textSize = (viewW * 0.042f).coerceIn(26f, 44f)
        subTextPaint.color = Color.parseColor("#E2E8F0")
        canvas.drawText(
            "Galibiyet: $playerWins / $totalRounds   •   Zorluk: ${selectedDifficulty.label}",
            viewW / 2f,
            viewH * 0.49f,
            subTextPaint
        )

        // TEKRAR
        btnBgPaint.color = Color.parseColor("#00F0FF")
        canvas.drawRoundRect(retryButtonRect, 22f, 22f, btnBgPaint)
        textPaint.textSize = (retryButtonRect.height() * 0.38f).coerceIn(28f, 46f)
        textPaint.color = Color.parseColor("#060913")
        canvas.drawText("TEKRAR", retryButtonRect.centerX(), retryButtonRect.centerY() + textPaint.textSize * 0.35f, textPaint)

        // MENÜ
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
                if (y >= dpadAreaTop - 30f) {
                    isSwiping = false
                    updateDpadDirection(x, y, player)
                } else {
                    isSwiping = true
                    swipeStartX = x
                    swipeStartY = y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isSwiping && y >= dpadAreaTop - 80f) {
                    updateDpadDirection(x, y, player)
                } else if (isSwiping) {
                    val dx = x - swipeStartX
                    val dy = y - swipeStartY
                    val threshold = 48f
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
        if (abs(dx) < 18f && abs(dy) < 18f) return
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
