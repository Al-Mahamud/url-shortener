package com.urlshortener.mapper;

import com.urlshortener.domain.Link;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * SQL lives in {@code resources/mapper/LinkMapper.xml} rather than in annotations here.
 * That is the point of choosing MyBatis for this project: the queries the hot path runs
 * are visible in one file, so "which statement is this phase trying to stop executing?"
 * has an answer you can point at.
 */
@Mapper
public interface LinkMapper {

    /**
     * Reserves the next id from {@code link_id_seq}.
     *
     * <p>Split out from {@link #insert} rather than done inside it, because from Phase 2
     * the short code is a pure function of this id — so the id has to exist before the row
     * is built, not as a side effect of writing it.
     *
     * <p>The cost is one extra round trip per create. Phase 6 removes it with HiLo block
     * allocation; until then it is a fair price for a code that cannot collide.
     */
    long nextId();

    /** Inserts a link whose id and code are already assigned. */
    int insert(Link link);

    /**
     * The Phase 1 hot-path query. Every redirect runs this.
     *
     * <p>From Phase 3 onward this should be called at most once per code per cache TTL,
     * and the load test asserts exactly that.
     */
    Link findByCode(@Param("code") String code);

    Link findById(@Param("id") Long id);

    /** Soft delete. Phase 3 pairs this with a cache eviction, in that order. */
    int deactivateByCode(@Param("code") String code);

    long countAll();

    /**
     * Every active code, for warming the Bloom filter at startup.
     *
     * <p>One query for the whole table is fine into the low millions and wrong beyond that —
     * at real scale you would page by id, or hold the filter in Redis so it is shared and
     * survives restarts.
     */
    List<String> findAllActiveCodes();
}
