import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

// Identification-only parity probe, not called by Android.
private fun evaluate(w: DoubleArray, d: DoubleArray, e: DoubleArray, r: DoubleArray,
                     energySource: Boolean, perEnergyReceiver: Boolean): Pair<Double, Double> {
    val power = when {
        energySource && !perEnergyReceiver -> 1
        !energySource && perEnergyReceiver -> -1
        else -> 0
    }
    val em = e.max()
    val rm = r.max()
    val weight = DoubleArray(w.size) { (e[it] / em) * (r[it] / rm) * (w[it] / 550.0).pow(power) }
    val film = DoubleArray(w.size) { weight[it] * 10.0.pow(-d[it]) }
    var clear = 0.0
    var signal = 0.0
    for (i in 0 until w.lastIndex) {
        val halfWidth = (w[i+1] - w[i]) / 2.0
        clear += halfWidth * (weight[i] + weight[i+1])
        signal += halfWidth * (film[i] + film[i+1])
    }
    require(clear > 1e-6)
    val ratio = signal / clear
    return ratio to if (ratio < 1.0) -log10(ratio) else 0.0
}

fun main() {
    val items = generateSequence(::readLine).filter { it.isNotBlank() }
    var n = 0
    var err = 0.0
    fun vector(s: String) = s.split(",").map(String::toDouble).toDoubleArray()
    for (line in items) {
        val v = line.split('\t')
        require(v.size == 9)
        val (ratio, d) = evaluate(vector(v[3]),vector(v[4]),vector(v[5]),vector(v[6]),
                                  v[1]=="relative_energy_per_nm",v[2]=="relative_response_per_energy")
        err = maxOf(err,abs(ratio-v[7].toDouble()),abs(d-v[8].toDouble()))
        check(err <= 2e-12) { "Kotlin parity mismatch at ${v[0]}: $err" }
        n++
    }
    require(n > 0)
    println("Kotlin host parity: $n cases, max |S/S0,D_scan| error $err")
}
