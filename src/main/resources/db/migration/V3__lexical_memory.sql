-- No automatic backfill of earlier messages. Parent terms are joined at read time.
CREATE TABLE chat_search_documents (
    chat_id bigint NOT NULL,
    message_id bigint NOT NULL,
    revision bigint GENERATED ALWAYS AS IDENTITY,
    terms tsvector NOT NULL,
    PRIMARY KEY (chat_id, message_id),
    FOREIGN KEY (chat_id, message_id) REFERENCES chat_messages(chat_id, message_id)
        ON DELETE CASCADE
);
CREATE INDEX idx_search_terms ON chat_search_documents USING gin(terms);
CREATE INDEX idx_chat_replies ON chat_messages(chat_id, reply_to_message_id)
    WHERE reply_to_message_id IS NOT NULL;

ALTER TABLE chat_search_documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE chat_search_documents FORCE ROW LEVEL SECURITY;
CREATE POLICY search_chat_scope ON chat_search_documents TO masha_app
    USING (chat_id = NULLIF(current_setting('app.chat_id', true), '')::bigint)
    WITH CHECK (chat_id = NULLIF(current_setting('app.chat_id', true), '')::bigint);
REVOKE ALL ON chat_search_documents FROM PUBLIC;
GRANT SELECT, INSERT, DELETE ON chat_search_documents TO masha_app;

-- Even a writer from Stage 1 must invalidate a previous version on edit.
CREATE FUNCTION invalidate_chat_search_document() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM public.chat_search_documents
    WHERE chat_id = OLD.chat_id AND message_id = OLD.message_id;
    RETURN NEW;
END
$$;
CREATE TRIGGER invalidate_chat_search_document AFTER UPDATE ON chat_messages
    FOR EACH ROW EXECUTE FUNCTION invalidate_chat_search_document();
