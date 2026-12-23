package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Test

class PictureWordsTest {
    private fun binding(
        model: String,
        baseUrl: String = "https://example.test/v1",
    ) = VpsModelBinding("worker", "test", model, baseUrl, "key")

    private fun eyes(
        blind: VpsModelBinding,
        vararg others: VpsModelBinding,
    ) = PictureWords.eyesFor(blind, others.toList()).map { it.model }

    @Test
    fun onBedrockTheSmallNovaLooksFirst() {
        val bedrock = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1"
        val ergo = binding("us.amazon.ergo-1.0", bedrock)

        assertEquals(listOf("us.amazon.nova-2-lite-v1:0"), eyes(ergo))
        assertEquals(listOf("us.amazon.nova-2-lite-v1:0", "Kimi-K3.1-Pro"), eyes(ergo, binding("Kimi-K3.1-Pro"), binding("DeepSeek-V4-Pro"), binding("Kimi-K3.1-Pro")))
        assertEquals("its key is the job's own", listOf(bedrock to "key"), PictureWords.eyesFor(ergo, emptyList()).map { it.baseUrl to it.apiKey })
    }

    @Test
    fun aModelThatRefusedThePictureIsNotAskedToDescribeIt() {
        val kimi = binding("Kimi-K3.1-Pro")

        assertEquals(emptyList<String>(), eyes(kimi, kimi))
        assertEquals(listOf("grok-4-1-fast-reasoning"), eyes(kimi, kimi, binding("grok-4-1-fast-reasoning"), binding("", "")))
    }
}
