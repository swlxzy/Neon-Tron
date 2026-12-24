package com.neontron.game

import android.graphics.Color

enum class Direction(val dx: Int, val dy: Int) {
    UP(0, -1),
    DOWN(0, 1),
    LEFT(-1, 0),
    RIGHT(1, 0);

    fun opposite(): Direction = when (this) {
        UP -> DOWN
        DOWN -> UP
        LEFT -> RIGHT
        RIGHT -> LEFT
    }

    fun left(): Direction = when (this) {
        UP -> LEFT
        LEFT -> DOWN
        DOWN -> RIGHT
        RIGHT -> UP
    }

    fun right(): Direction = when (this) {
        UP -> RIGHT
        RIGHT -> DOWN
        DOWN -> LEFT
        LEFT -> UP
    }
}

enum class Difficulty(val label: String) {
    EASY("KOLAY"),
    MEDIUM("ORTA"),
    HARD("ZEKİ")
}

enum class GameState {
    MENU,
    COUNTDOWN,
    PLAYING,
    GAME_OVER
}

/**
 * Yatay (Landscape) telefon ekranlarına göre ölçeklenen arena boyutları.
 */
data class ArenaConfig(
    val cols: Int,
    val rows: Int,
    val tickMs: Long
) {
    companion object {
        fun forPlayerCount(count: Int): ArenaConfig = when (count) {
            2 -> ArenaConfig(cols = 56, rows = 36, tickMs = 68L)
            3 -> ArenaConfig(cols = 64, rows = 40, tickMs = 70L)
            4 -> ArenaConfig(cols = 72, rows = 44, tickMs = 72L)
            5 -> ArenaConfig(cols = 80, rows = 48, tickMs = 74L)
            6 -> ArenaConfig(cols = 88, rows = 52, tickMs = 76L)
            7 -> ArenaConfig(cols = 96, rows = 56, tickMs = 78L)
            else -> ArenaConfig(cols = 104, rows = 60, tickMs = 80L)
        }
    }
}

class Bike(
    val id: Int, // 1 = Oyuncu, 2..8 = Botlar
    val isPlayer: Boolean,
    val color: Int,
    val glowColor: Int,
    val name: String,
    var x: Int,
    var y: Int,
    var dir: Direction,
    var alive: Boolean = true
) {
    private val inputQueue = ArrayDeque<Direction>(3)

    fun queueDirection(next: Direction) {
        val reference = inputQueue.lastOrNull() ?: dir
        if (next == reference || next == reference.opposite()) return
        if (inputQueue.size < 2) {
            inputQueue.addLast(next)
        } else {
            inputQueue.removeLast()
            inputQueue.addLast(next)
        }
    }

    fun consumeDirection() {
        if (inputQueue.isNotEmpty()) {
            val next = inputQueue.removeFirst()
            if (next != dir.opposite()) {
                dir = next
            }
        }
    }

    fun clearQueue() {
        inputQueue.clear()
    }
}

class Particle(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var life: Float,
    val maxLife: Float,
    val size: Float,
    val color: Int
)

object BikePalette {
    val colors = intArrayOf(
        Color.parseColor("#00F0FF"), // Oyuncu: Neon Camgöbeği
        Color.parseColor("#FF2E63"), // Bot 1: Neon Kırmızı
        Color.parseColor("#39FF14"), // Bot 2: Neon Yeşil
        Color.parseColor("#FF9900"), // Bot 3: Neon Turuncu
        Color.parseColor("#D946EF"), // Bot 4: Neon Fuşya
        Color.parseColor("#FFE600"), // Bot 5: Neon Sarı
        Color.parseColor("#8B5CF6"), // Bot 6: Neon Mor
        Color.parseColor("#00FFAA")  // Bot 7: Neon Mint
    )

    val glowColors = intArrayOf(
        Color.parseColor("#5500F0FF"),
        Color.parseColor("#55FF2E63"),
        Color.parseColor("#5539FF14"),
        Color.parseColor("#55FF9900"),
        Color.parseColor("#55D946EF"),
        Color.parseColor("#55FFE600"),
        Color.parseColor("#558B5CF6"),
        Color.parseColor("#5500FFAA")
    )

    val names = arrayOf(
        "SEN", "BOT 1", "BOT 2", "BOT 3", "BOT 4", "BOT 5", "BOT 6", "BOT 7"
    )
}
