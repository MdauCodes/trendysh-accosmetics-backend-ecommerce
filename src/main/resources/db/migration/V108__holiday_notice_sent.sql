-- Who has had the "your order is safe" notice for a closure, so nobody gets it twice.
CREATE TABLE holiday_notice_sent (
    notice_key VARCHAR(60)  NOT NULL,
    email      VARCHAR(320) NOT NULL,
    sent_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (notice_key, email)
);
