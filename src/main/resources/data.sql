INSERT INTO scrip (code, name, sector, last_price) VALUES
                                                       ('BEXIMCO', 'Beximco Limited', 'Textile', 118.40),
                                                       ('GP', 'Grameenphone Ltd', 'Telecom', 240.00),
                                                       ('SQURPHARMA', 'Square Pharmaceuticals', 'Pharma', 210.50),
                                                       ('BATBC', 'British American Tobacco','Tobacco', 510.00)
    ON CONFLICT (code) DO NOTHING;