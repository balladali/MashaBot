-- available_at moves on every lease and retry. Keep the original queue time.
ALTER TABLE chat_embeddings ADD COLUMN queued_at timestamptz NOT NULL DEFAULT now();

CREATE FUNCTION reset_embedding_queue_time() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.queued_at := now();
    RETURN NEW;
END
$$;
CREATE TRIGGER reset_embedding_queue_time BEFORE UPDATE OF state ON chat_embeddings
    FOR EACH ROW WHEN (NEW.state='PENDING' AND NEW.attempts=0)
    EXECUTE FUNCTION reset_embedding_queue_time();
