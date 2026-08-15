package com.urlshortener.mapper;

import com.urlshortener.domain.ClickEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface ClickEventMapper {

    /**
     * As of Phase 4 this is only ever called by the analytics worker, never by a request
     * thread — and usually through an {@code ExecutorType.BATCH} session, so a list of these
     * becomes one JDBC batch rather than N round trips.
     *
     * <p>The statement itself did not change between Phase 1 and Phase 4. Only <em>who</em>
     * calls it and <em>when</em> changed, and that was the entire performance problem.
     */
    int insert(ClickEvent event);

    /**
     * Aggregates raw events on the fly. Fine at Phase 1 volumes and quietly awful later —
     * which is the motivation for the {@code link_daily_stat} rollup in Phase 4.
     */
    List<Map<String, Object>> countByDay(@Param("linkId") Long linkId,
                                         @Param("from") OffsetDateTime from,
                                         @Param("to") OffsetDateTime to);

    long countByLinkId(@Param("linkId") Long linkId);

    long countAll();
}
