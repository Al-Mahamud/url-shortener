package com.urlshortener.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

@Mapper
public interface LinkDailyStatMapper {

    /**
     * Adds to a day's click count, inserting the row if it is the first click that day.
     *
     * <p>A single MERGE rather than SELECT-then-INSERT-or-UPDATE. With several workers
     * running, the read-then-write version races: two consumers both see "no row", both
     * insert, and one gets a primary key violation. MERGE makes it one atomic statement.
     *
     * @param day ISO date string ({@code 2026-08-15}), converted in SQL
     */
    int incrementClicks(@Param("linkId") Long linkId,
                        @Param("day") String day,
                        @Param("delta") Long delta);

    /** Serves the stats API. Reads the rollup, never the raw events. */
    List<Map<String, Object>> findRange(@Param("linkId") Long linkId,
                                        @Param("from") String from,
                                        @Param("to") String to);

    long totalClicks(@Param("linkId") Long linkId);
}
