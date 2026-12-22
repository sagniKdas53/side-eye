package io.github.sagnikdas53.sideeye.pano

import kotlin.math.sqrt

/** Collects weighted linear equations and finds the values that fit them best. */
internal class LeastSquares(private val size: Int) {
    private val a = Array(size) { DoubleArray(size) }
    private val b = DoubleArray(size)

    /** Adds the equation: sum of coefficient * unknown = [target]. */
    fun add(unknowns: IntArray, coefficients: DoubleArray, target: Double, weight: Double) {
        for (i in unknowns.indices) {
            val scaled = coefficients[i] * weight
            b[unknowns[i]] += scaled * target
            for (j in unknowns.indices) a[unknowns[i]][unknowns[j]] += scaled * coefficients[j]
        }
    }

    /** Cholesky's method. Every unknown needs at least one equation of its own, however weak. */
    fun solve(): DoubleArray {
        val l = Array(size) { DoubleArray(size) }
        for (i in 0 until size) for (j in 0..i) {
            var sum = a[i][j]
            for (k in 0 until j) sum -= l[i][k] * l[j][k]
            l[i][j] = if (i == j) sqrt(sum.also { check(it > 0) { "Unknown $i has no equation" } }) else sum / l[j][j]
        }
        val x = b.copyOf()
        for (i in 0 until size) {
            for (k in 0 until i) x[i] -= l[i][k] * x[k]
            x[i] /= l[i][i]
        }
        for (i in size - 1 downTo 0) {
            for (k in i + 1 until size) x[i] -= l[k][i] * x[k]
            x[i] /= l[i][i]
        }
        return x
    }
}
