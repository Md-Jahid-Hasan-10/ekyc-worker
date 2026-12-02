package com.ekyc.worker.document;

import java.util.UUID;

/**
 * Thrown when a document cannot be found.
 *
 * <p><strong>WHY THIS EXCEPTION DOES NOT SAY WHY.</strong> It covers two cases that
 * must look identical from outside:
 *
 * <ul>
 *   <li>the document does not exist;
 *   <li>the document exists but belongs to another tenant.
 * </ul>
 *
 * <p>The second case is the important one. The Row Level Security policy filters by
 * {@code client_id}, so a cross-tenant lookup returns no rows — not an error, no rows.
 * If the exception distinguished the two, then a caller could probe for the existence
 * of another tenant's document ids: "not found" versus "found but not yours" is an
 * existence oracle over another tenant's data.
 *
 * <p>So both cases produce the same exception with the same message, and the message
 * names only the id that was asked for.
 */
public class DocumentNotFoundException extends RuntimeException {

    /**
     * Creates the exception for a document id.
     *
     * @param id the id that was looked up
     */
    public DocumentNotFoundException(UUID id) {
        super("no document with id " + id + " is available to this tenant.");
    }
}
