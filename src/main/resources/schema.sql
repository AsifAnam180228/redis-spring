CREATE TABLE IF NOT EXISTS scrip (
    code VARCHAR(20) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    sector VARCHAR(60) NOT NULL,
    last_price NUMERIC(12,2) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT now()
    );

CREATE TABLE IF NOT EXISTS trade_order (
                                           id BIGSERIAL PRIMARY KEY,
                                           client_id VARCHAR(40) NOT NULL,
    scrip_code VARCHAR(20) NOT NULL REFERENCES scrip(code),
    side VARCHAR(4) NOT NULL,
    qty INTEGER NOT NULL,
    price NUMERIC(12,2) NOT NULL,
    status VARCHAR(20) NOT NULL,
    idem_key VARCHAR(80),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_order_idem UNIQUE (client_id, idem_key) -- the real safety net (Step 7)
    );