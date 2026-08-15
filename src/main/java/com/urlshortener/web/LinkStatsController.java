package com.urlshortener.web;

import com.urlshortener.domain.Link;
import com.urlshortener.mapper.LinkDailyStatMapper;
import com.urlshortener.service.LinkService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Click statistics, served entirely from the daily rollup.
 *
 * <p>The raw {@code click_event} table is never queried here. That is the point of building
 * the rollup: this endpoint costs one row per day in the range whether the link has had ten
 * clicks or ten million, so its cost is bounded by the size of the <em>question</em> rather
 * than the size of the data.
 */
@RestController
@RequestMapping("/api/v1/links/{code}/stats")
public class LinkStatsController {

    private final LinkService linkService;
    private final LinkDailyStatMapper statMapper;

    public LinkStatsController(LinkService linkService, LinkDailyStatMapper statMapper) {
        this.linkService = linkService;
        this.statMapper = statMapper;
    }

    @GetMapping
    public Map<String, Object> stats(
            @PathVariable String code,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {

        Link link = linkService.findByCode(code);

        LocalDate end = to != null ? to : LocalDate.now();
        LocalDate begin = from != null ? from : end.minusDays(29);

        List<Map<String, Object>> daily =
                statMapper.findRange(link.getId(), begin.toString(), end.toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("from", begin.toString());
        out.put("to", end.toString());
        out.put("totalClicks", statMapper.totalClicks(link.getId()));
        out.put("daily", daily);
        // Analytics are asynchronous and lossy by design, so a caller comparing this against
        // their own numbers deserves to be told rather than left to discover it.
        out.put("note", "counts are eventually consistent; recent clicks may still be in flight");
        return out;
    }
}
