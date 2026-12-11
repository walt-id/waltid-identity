CREATE TABLE wallet_card (
    position INTEGER PRIMARY KEY,
    wallet_id TEXT NOT NULL,
    card_id TEXT NOT NULL,
    payload BLOB NOT NULL,
    UNIQUE (wallet_id, card_id)
);

INSERT INTO wallet_card(wallet_id, card_id, payload) VALUES (?, ?, ?)
ON CONFLICT(wallet_id, card_id) DO UPDATE SET payload = excluded.payload;

SELECT card_id, payload FROM wallet_card WHERE wallet_id = ? ORDER BY position;
SELECT payload FROM wallet_card WHERE wallet_id = ? AND card_id = ?;
SELECT card_id FROM wallet_card WHERE wallet_id = ? ORDER BY position;
DELETE FROM wallet_card WHERE wallet_id = ? AND card_id = ?;
