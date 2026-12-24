package com.neontron.game

import kotlin.math.abs
import kotlin.random.Random

/**
 * Sıfır çöp üretmeye (zero-GC) odaklanan yüksek performanslı Tron Yapay Zekası.
 * Flood Fill (alan sayma) ve çok kaynaklı Voronoi (bölge hakimiyeti) algoritmalarıyla
 * hem kendi çizgisinin içinde ölmez hem de oyuncuyu stratejik olarak sıkıştırır.
 */
class TronAI(private var cols: Int, private var rows: Int) {

    private var queue = IntArray(cols * rows)
    private var visited = IntArray(cols * rows)
    private var stamp = 1

    // Voronoi tamponları
    private var distOwner = IntArray(cols * rows)
    private var distVal = IntArray(cols * rows)
    private var vQueue = IntArray(cols * rows)

    fun resize(newCols: Int, newRows: Int) {
        if (newCols == cols && newRows == rows) return
        cols = newCols
        rows = newRows
        val size = cols * rows
        queue = IntArray(size)
        visited = IntArray(size)
        distOwner = IntArray(size)
        distVal = IntArray(size)
        vQueue = IntArray(size)
        stamp = 1
    }

    fun chooseDirection(
        bot: Bike,
        grid: IntArray,
        allBikes: List<Bike>,
        difficulty: Difficulty
    ): Direction {
        val candidates = arrayOf(bot.dir, bot.dir.left(), bot.dir.right())
        val valid = ArrayList<Direction>(3)

        for (d in candidates) {
            val nx = bot.x + d.dx
            val ny = bot.y + d.dy
            if (isFree(nx, ny, grid)) {
                valid.add(d)
            }
        }

        if (valid.isEmpty()) return bot.dir
        if (valid.size == 1) return valid[0]

        return when (difficulty) {
            Difficulty.EASY -> chooseEasy(bot, valid, grid)
            Difficulty.MEDIUM -> chooseMedium(bot, valid, grid, allBikes)
            Difficulty.HARD -> chooseHardVoronoi(bot, valid, grid, allBikes)
        }
    }

    private fun chooseEasy(bot: Bike, valid: List<Direction>, grid: IntArray): Direction {
        // %25 ihtimalle rastgele güvenli yön seçer, diğer durumlarda düz mesafesi uzun olana gider
        if (Random.nextFloat() < 0.25f) {
            return valid[Random.nextInt(valid.size)]
        }
        var bestDir = valid[0]
        var bestScore = -1
        for (d in valid) {
            val line = straightRunLength(bot.x + d.dx, bot.y + d.dy, d, grid)
            val space = floodFill(bot.x + d.dx, bot.y + d.dy, grid, maxNodes = 80)
            val score = space * 2 + line
            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    private fun chooseMedium(
        bot: Bike,
        valid: List<Direction>,
        grid: IntArray,
        allBikes: List<Bike>
    ): Direction {
        var bestDir = valid[0]
        var bestScore = Double.NEGATIVE_INFINITY

        for (d in valid) {
            val nx = bot.x + d.dx
            val ny = bot.y + d.dy
            val space = floodFill(nx, ny, grid, maxNodes = 420)
            val exits = countFreeNeighbors(nx, ny, grid)

            var score = space * 10.0 + exits * 4.0

            // Kafa kafaya çarpışma riski cezası
            if (isRiskyHeadOn(nx, ny, bot.id, allBikes)) {
                score -= 180.0
            }

            // Düz gitme hafif avantajı (daha akıcı ve stabil hareket)
            if (d == bot.dir) score += 2.0

            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    private fun chooseHardVoronoi(
        bot: Bike,
        valid: List<Direction>,
        grid: IntArray,
        allBikes: List<Bike>
    ): Direction {
        var bestDir = valid[0]
        var bestScore = Double.NEGATIVE_INFINITY

        val aliveEnemies = allBikes.filter { it.alive && it.id != bot.id }
        val maxFlood = (cols * rows).coerceAtMost(900)

        for (d in valid) {
            val nx = bot.x + d.dx
            val ny = bot.y + d.dy

            // 1. Kesin erişilebilir boş alan (kendi kendini hapsetmeme garantisi)
            val myReach = floodFill(nx, ny, grid, maxNodes = maxFlood)

            // 2. Voronoi bölge hakimiyeti: ben mi daha önce ulaşırım, rakipler mi?
            val voronoi = computeVoronoiScore(bot.id, nx, ny, grid, aliveEnemies)

            // 3. Dar koridor ve çıkmaz sokak kontrolü
            val exits = countFreeNeighbors(nx, ny, grid)
            val chamberPenalty = if (myReach < 20) -2000.0 + myReach * 40.0 else 0.0
            val corridorPenalty = if (exits == 0) -1500.0 else if (exits == 1) -12.0 else 0.0

            // 4. Duvar/iz sıyırma (daha verimli alan paketleme - kendi alanını israf etmez)
            val wallTouchBonus = (3 - exits).coerceAtLeast(0) * 1.8

            // 5. Kafa kafaya çarpışma riski (beraberlikten kaçın, rakibin önünü kes)
            val headOnPenalty = if (isRiskyHeadOn(nx, ny, bot.id, aliveEnemies)) -450.0 else 0.0

            // 6. Oyuncuya yakın ve onu daraltan hamlelere ufak agresiflik bonusu
            var chaseBonus = 0.0
            val nearestEnemy = aliveEnemies.minByOrNull { abs(it.x - nx) + abs(it.y - ny) }
            if (nearestEnemy != null && myReach > 60) {
                val distBefore = abs(nearestEnemy.x - bot.x) + abs(nearestEnemy.y - bot.y)
                val distAfter = abs(nearestEnemy.x - nx) + abs(nearestEnemy.y - ny)
                // Çok dibine girmeden (5 kare üstü) yavaşça sıkıştır
                if (distAfter in 4..18 && distAfter < distBefore) {
                    chaseBonus = 6.5
                }
                if (nearestEnemy.isPlayer && distAfter in 4..14) {
                    chaseBonus += 3.5
                }
            }

            // 7. Hafif düz gitme tercihi
            val straightBonus = if (d == bot.dir) 1.5 else 0.0

            val totalScore =
                voronoi * 12.0 +
                myReach * 3.5 +
                chamberPenalty +
                corridorPenalty +
                wallTouchBonus +
                headOnPenalty +
                chaseBonus +
                straightBonus

            if (totalScore > bestScore) {
                bestScore = totalScore
                bestDir = d
            }
        }
        return bestDir
    }

    /**
     * Çok kaynaklı BFS ile Voronoi bölge skoru:
     * +1 -> bu kareye bot herkesten önce ulaşır
     * -1 -> bu kareye düşman daha önce ulaşır
     */
    private fun computeVoronoiScore(
        botId: Int,
        startX: Int,
        startY: Int,
        grid: IntArray,
        enemies: List<Bike>
    ): Int {
        if (enemies.isEmpty()) return floodFill(startX, startY, grid, maxNodes = 400)

        nextStamp()
        var head = 0
        var tail = 0
        var myCells = 0
        var enemyCells = 0

        val startIdx = startY * cols + startX
        visited[startIdx] = stamp
        distOwner[startIdx] = botId
        distVal[startIdx] = 0
        vQueue[tail++] = startIdx

        // Düşmanların mevcut konumlarından 1 adım ötesi (geçerli çıkışları) başlangıç noktası
        for (enemy in enemies) {
            val eMoves = arrayOf(enemy.dir, enemy.dir.left(), enemy.dir.right())
            for (ed in eMoves) {
                val ex = enemy.x + ed.dx
                val ey = enemy.y + ed.dy
                if (!isFree(ex, ey, grid)) continue
                val eIdx = ey * cols + ex
                if (visited[eIdx] == stamp) continue
                visited[eIdx] = stamp
                distOwner[eIdx] = enemy.id
                distVal[eIdx] = 0
                vQueue[tail++] = eIdx
            }
        }

        // Performans için tüm grid yerine en yakın kritik dalgayı hesapla
        val maxVisit = (cols * rows).coerceAtMost(950)
        var processed = 0

        while (head < tail && processed < maxVisit) {
            val curr = vQueue[head++]
            processed++
            val cx = curr % cols
            val cy = curr / cols
            val owner = distOwner[curr]
            val nextDist = distVal[curr] + 1

            if (owner == botId) {
                myCells++
            } else if (owner > 0) {
                enemyCells++
            }

            // 4 komşu
            if (cy > 0) {
                val ni = curr - cols
                if (grid[ni] == 0) {
                    if (visited[ni] != stamp) {
                        visited[ni] = stamp
                        distOwner[ni] = owner
                        distVal[ni] = nextDist
                        vQueue[tail++] = ni
                    } else if (distVal[ni] == nextDist && distOwner[ni] != owner) {
                        distOwner[ni] = -1 // Eşit mesafe: nötr sınır
                    }
                }
            }
            if (cy < rows - 1) {
                val ni = curr + cols
                if (grid[ni] == 0) {
                    if (visited[ni] != stamp) {
                        visited[ni] = stamp
                        distOwner[ni] = owner
                        distVal[ni] = nextDist
                        vQueue[tail++] = ni
                    } else if (distVal[ni] == nextDist && distOwner[ni] != owner) {
                        distOwner[ni] = -1
                    }
                }
            }
            if (cx > 0) {
                val ni = curr - 1
                if (grid[ni] == 0) {
                    if (visited[ni] != stamp) {
                        visited[ni] = stamp
                        distOwner[ni] = owner
                        distVal[ni] = nextDist
                        vQueue[tail++] = ni
                    } else if (distVal[ni] == nextDist && distOwner[ni] != owner) {
                        distOwner[ni] = -1
                    }
                }
            }
            if (cx < cols - 1) {
                val ni = curr + 1
                if (grid[ni] == 0) {
                    if (visited[ni] != stamp) {
                        visited[ni] = stamp
                        distOwner[ni] = owner
                        distVal[ni] = nextDist
                        vQueue[tail++] = ni
                    } else if (distVal[ni] == nextDist && distOwner[ni] != owner) {
                        distOwner[ni] = -1
                    }
                }
            }
        }

        // Kendi alanını büyütüp rakibinkini küçültmeye öncelik ver
        return (myCells * 2) - enemyCells
    }

    private fun floodFill(startX: Int, startY: Int, grid: IntArray, maxNodes: Int): Int {
        nextStamp()
        var head = 0
        var tail = 0
        var count = 0

        val startIdx = startY * cols + startX
        visited[startIdx] = stamp
        queue[tail++] = startIdx

        while (head < tail && count < maxNodes) {
            val curr = queue[head++]
            count++
            val cx = curr % cols
            val cy = curr / cols

            if (cy > 0) {
                val ni = curr - cols
                if (grid[ni] == 0 && visited[ni] != stamp) {
                    visited[ni] = stamp
                    queue[tail++] = ni
                }
            }
            if (cy < rows - 1) {
                val ni = curr + cols
                if (grid[ni] == 0 && visited[ni] != stamp) {
                    visited[ni] = stamp
                    queue[tail++] = ni
                }
            }
            if (cx > 0) {
                val ni = curr - 1
                if (grid[ni] == 0 && visited[ni] != stamp) {
                    visited[ni] = stamp
                    queue[tail++] = ni
                }
            }
            if (cx < cols - 1) {
                val ni = curr + 1
                if (grid[ni] == 0 && visited[ni] != stamp) {
                    visited[ni] = stamp
                    queue[tail++] = ni
                }
            }
        }
        return count
    }

    private fun straightRunLength(x: Int, y: Int, dir: Direction, grid: IntArray): Int {
        var cx = x
        var cy = y
        var len = 0
        while (len < 20 && isFree(cx, cy, grid)) {
            len++
            cx += dir.dx
            cy += dir.dy
        }
        return len
    }

    private fun countFreeNeighbors(x: Int, y: Int, grid: IntArray): Int {
        var count = 0
        if (isFree(x + 1, y, grid)) count++
        if (isFree(x - 1, y, grid)) count++
        if (isFree(x, y + 1, grid)) count++
        if (isFree(x, y - 1, grid)) count++
        return count
    }

    private fun isRiskyHeadOn(nx: Int, ny: Int, selfId: Int, bikes: List<Bike>): Boolean {
        for (other in bikes) {
            if (!other.alive || other.id == selfId) continue
            val dist = abs(other.x - nx) + abs(other.y - ny)
            if (dist <= 1) return true
        }
        return false
    }

    private fun isFree(x: Int, y: Int, grid: IntArray): Boolean {
        if (x < 0 || x >= cols || y < 0 || y >= rows) return false
        return grid[y * cols + x] == 0
    }

    private fun nextStamp() {
        stamp++
        if (stamp == Int.MAX_VALUE) {
            visited.fill(0)
            stamp = 1
        }
    }
}
