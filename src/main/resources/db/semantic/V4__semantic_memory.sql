-- The operator provisions vector separately. No history is enqueued by Flyway.
CREATE TABLE chat_embeddings (
    chat_id bigint NOT NULL,
    message_id bigint NOT NULL,
    historical boolean NOT NULL,
    state text NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING','PROCESSING','INDEXED','FAILED')),
    attempts integer NOT NULL DEFAULT 0,
    available_at timestamptz NOT NULL DEFAULT now(),
    claim uuid,
    model_name text,
    model_version text,
    revision bigint,
    parent_revision bigint,
    embedding vector(384),
    indexed_at timestamptz,
    PRIMARY KEY (chat_id,message_id),
    FOREIGN KEY (chat_id,message_id) REFERENCES chat_search_documents(chat_id,message_id)
        ON DELETE CASCADE,
    CHECK ((state='PROCESSING') = (claim IS NOT NULL)),
    CHECK ((state='INDEXED') = (embedding IS NOT NULL)),
    CHECK (state <> 'INDEXED' OR
        (revision IS NOT NULL AND model_name IS NOT NULL AND model_version IS NOT NULL))
);
CREATE INDEX idx_embedding_work ON chat_embeddings(chat_id,available_at,message_id)
    WHERE state IN ('PENDING','PROCESSING');
ALTER TABLE chat_embeddings ENABLE ROW LEVEL SECURITY;
ALTER TABLE chat_embeddings FORCE ROW LEVEL SECURITY;
CREATE POLICY embedding_chat_scope ON chat_embeddings TO masha_app
    USING (chat_id = NULLIF(current_setting('app.chat_id',true),'')::bigint)
    WITH CHECK (chat_id = NULLIF(current_setting('app.chat_id',true),'')::bigint);
REVOKE ALL ON chat_embeddings FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON chat_embeddings TO masha_app;

-- A new, changed or removed parent cancels even an in-flight batch. No text is copied.
CREATE FUNCTION invalidate_reply_embeddings() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    cid bigint := coalesce(NEW.chat_id, OLD.chat_id);
    mid bigint := coalesce(NEW.message_id, OLD.message_id);
BEGIN
    UPDATE public.chat_embeddings e
    SET state='PENDING', embedding=NULL, claim=NULL, attempts=0,
        revision=NULL, parent_revision=NULL, indexed_at=NULL, available_at=now()
    FROM public.chat_messages child
    WHERE child.chat_id=cid AND child.reply_to_message_id=mid
      AND e.chat_id=cid AND e.message_id=child.message_id
      AND (e.parent_revision IS NOT NULL OR e.state IN ('PROCESSING','FAILED')
           OR (TG_OP='INSERT' AND EXISTS (
               SELECT FROM public.chat_messages parent
               WHERE parent.chat_id=cid AND parent.message_id=mid
                 AND parent.thread_id IS NOT DISTINCT FROM child.thread_id
                 AND (parent.telegram_date,parent.message_id)<(child.telegram_date,child.message_id))));
    RETURN NULL;
END
$$;
CREATE TRIGGER invalidate_reply_embeddings AFTER INSERT OR DELETE ON chat_search_documents
    FOR EACH ROW EXECUTE FUNCTION invalidate_reply_embeddings();
