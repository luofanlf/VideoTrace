CREATE TABLE media_file (
    id BIGINT NOT NULL AUTO_INCREMENT,
    identifier CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    filename VARCHAR(255) NOT NULL,
    total_size BIGINT NOT NULL,
    object_key VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_media_identifier (identifier)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
