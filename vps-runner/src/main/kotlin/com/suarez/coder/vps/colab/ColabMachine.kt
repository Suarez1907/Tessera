package com.suarez.coder.vps.colab

/** A kind of machine that Colab lends. */
internal enum class ColabMachine(
    val id: String,
    /** What the program has to be told for it. */
    val flags: List<String>,
    val about: String,
    /** Compute units an hour as people measured them; Google publishes none. What this account really pays is noted once it was used. */
    val usualRate: Double,
) {
    CPU("cpu", emptyList(), "2 cores, 12 GB memory", 0.08),
    CPU_HIGH("cpu-high", listOf("--high-mem"), "8 cores, 51 GB memory", 0.14),
    T4("t4", listOf("--gpu", "T4"), "GPU with 16 GB, 2 cores, 12 GB memory", 1.2),
    L4("l4", listOf("--gpu", "L4"), "GPU with 24 GB, 12 cores, 52 GB memory", 1.9),
    A100("a100", listOf("--gpu", "A100"), "GPU with 40 or 80 GB, 12 cores, 83 GB memory", 7.5),
    G4("g4", listOf("--gpu", "G4"), "GPU with 96 GB, 48 cores, 176 GB memory", 10.0),
    H100("h100", listOf("--gpu", "H100"), "the fastest GPU, 80 GB", 18.0),
    TPU_V5E1("tpu-v5e1", listOf("--tpu", "v5e1"), "TPU, 47 GB memory", 2.9),
    TPU_V6E1("tpu-v6e1", listOf("--tpu", "v6e1"), "TPU, 172 GB memory", 4.1),
    ;

    companion object {
        fun of(id: String): ColabMachine? = entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) } ?: ALSO_CALLED[id.trim().lowercase()]

        private val ALSO_CALLED = mapOf("gpu" to T4, "tpu" to TPU_V5E1, "v5e1" to TPU_V5E1, "v6e1" to TPU_V6E1, "cpu-highmem" to CPU_HIGH, "cpu_high" to CPU_HIGH, "high-mem" to CPU_HIGH)
    }
}
