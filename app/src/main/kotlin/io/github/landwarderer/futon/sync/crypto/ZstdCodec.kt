package io.github.landwarderer.futon.sync.crypto

import com.github.luben.zstd.Zstd

/**
 * Client-side Zstandard compression wrapper for consolidated vault snapshots.
 */
object ZstdCodec {

	private const val DEFAULT_COMPRESSION_LEVEL = 3
	private const val MAX_DECOMPRESSED_BYTES = 64L * 1024L * 1024L // 64 MiB safety cap

	fun compress(input: ByteArray, level: Int = DEFAULT_COMPRESSION_LEVEL): ByteArray {
		return Zstd.compress(input, level)
	}

	fun decompress(compressed: ByteArray): ByteArray {
		val expectedSize = Zstd.getFrameContentSize(compressed)
		require(expectedSize >= 0L) {
			"Invalid or unknown Zstd frame content size: $expectedSize"
		}
		require(expectedSize <= MAX_DECOMPRESSED_BYTES) {
			"Zstd decompressed size ($expectedSize bytes) exceeds safety limit"
		}
		if (expectedSize == 0L) {
			return ByteArray(0)
		}
		val output = ByteArray(expectedSize.toInt())
		val actualSize = Zstd.decompress(output, compressed)
		if (Zstd.isError(actualSize)) {
			throw IllegalStateException("Zstd decompression failed: ${Zstd.getErrorName(actualSize)}")
		}
		return if (actualSize == expectedSize) output else output.copyOf(actualSize.toInt())
	}
}
