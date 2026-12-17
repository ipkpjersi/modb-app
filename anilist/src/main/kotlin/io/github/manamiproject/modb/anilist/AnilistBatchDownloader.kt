package io.github.manamiproject.modb.anilist

import io.github.manamiproject.modb.core.config.AnimeId

/**
 * Downloads the raw data of multiple anime with a single request.
 * @since 1.16.0
 */
public interface AnilistBatchDownloader {

    /**
     * Downloads multiple anime at once.
     * @since 1.16.0
     * @param ids IDs of the anime. Must contain between 1 and [MAX_BATCH_SIZE] IDs.
     * @return Raw data by anime ID. IDs which anilist doesn't know are missing in the result.
     */
    public suspend fun downloadBatch(ids: Collection<AnimeId>): Map<AnimeId, String>

    public companion object {
        /**
         * Maximum number of entries which the API returns for a single request.
         * @since 1.16.0
         */
        public const val MAX_BATCH_SIZE: Int = 50
    }
}
