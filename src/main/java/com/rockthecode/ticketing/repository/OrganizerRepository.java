package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

/** SQL only; executes against the handle it is given. */
public final class OrganizerRepository {

    public boolean exists(Handle handle, long id) {
        return handle.createQuery("select exists(select 1 from organizers where id = :id)")
                .bind("id", id)
                .mapTo(Boolean.class)
                .one();
    }
}
