package com.nbh.backend.order.controller;

import com.nbh.backend.order.dto.HolidayNoticeDtos.Preview;
import com.nbh.backend.order.dto.HolidayNoticeDtos.SendResult;
import com.nbh.backend.order.service.HolidayNoticeService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** Staff send the "your order is safe" notice during a shop closure. See {@link HolidayNoticeService}. */
@RestController
@RequestMapping("/api/v1/admin/orders/holiday-notice")
@PreAuthorize("hasAuthority('PERM_ORDER_MANAGE_ALL')")
public class HolidayNoticeController {

    private final HolidayNoticeService notice;

    public HolidayNoticeController(HolidayNoticeService notice) {
        this.notice = notice;
    }

    @GetMapping("/preview")
    public Preview preview(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since) {
        return notice.preview(since);
    }

    @PostMapping("/test")
    public void test(@RequestParam String to) {
        notice.sendTest(to);
    }

    @PostMapping("/send")
    public SendResult send(@RequestParam int expectedCustomers,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since) {
        return notice.send(expectedCustomers, since);
    }
}
