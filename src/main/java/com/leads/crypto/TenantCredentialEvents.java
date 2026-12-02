package com.leads.crypto;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.event.spi.PostUpdateEvent;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.event.spi.PreUpdateEvent;
import org.hibernate.event.spi.PreUpdateEventListener;
import org.hibernate.persister.entity.EntityPersister;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Module 11 P2: tells the credential converters which organization's data key to use. Hibernate fires the pre-insert
 * / pre-update event of an entity immediately before it binds that entity's column values (where the converters run),
 * and the post event right after; in between, {@link TenantSecrets#writingFor()} is the entity's org when
 * {@code crypto.tenant_keys} is on for it, and null (= the v1 format, as before) otherwise. The entity object and
 * Hibernate's snapshot keep the plaintext, so dirty checking is unaffected.
 */
@Component
public class TenantCredentialEvents implements PreInsertEventListener, PreUpdateEventListener, PostInsertEventListener, PostUpdateEventListener {

    private final EntityManagerFactory emf;
    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    /** A company never changes organization. */
    private final Cache<Long, Long> orgOfCompany = Caffeine.newBuilder().maximumSize(50_000).expireAfterWrite(Duration.ofHours(1)).build();

    public TenantCredentialEvents(EntityManagerFactory emf, JdbcTemplate jdbc, FeatureFlags flags) {
        this.emf = emf;
        this.jdbc = jdbc;
        this.flags = flags;
    }

    @PostConstruct
    void register() {
        EventListenerRegistry registry = emf.unwrap(SessionFactoryImplementor.class).getServiceRegistry().getService(EventListenerRegistry.class);
        registry.appendListeners(EventType.PRE_INSERT, this);
        registry.appendListeners(EventType.PRE_UPDATE, this);
        registry.appendListeners(EventType.POST_INSERT, this);
        registry.appendListeners(EventType.POST_UPDATE, this);
    }

    @Override
    public boolean onPreInsert(PreInsertEvent event) {
        before(event.getEntity());
        return false;
    }

    @Override
    public boolean onPreUpdate(PreUpdateEvent event) {
        before(event.getEntity());
        return false;
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        if (event.getEntity() instanceof CredentialOwner) TenantSecrets.setWritingFor(null);
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        if (event.getEntity() instanceof CredentialOwner) TenantSecrets.setWritingFor(null);
    }

    @Override
    public boolean requiresPostCommitHandling(EntityPersister persister) { return false; }

    private void before(Object entity) {
        if (!(entity instanceof CredentialOwner owner)) return;
        Long org = organizationOf(owner.credentialCompanyId());
        TenantSecrets.setWritingFor(org != null && flags.isOn(FeatureFlag.CRYPTO_TENANT_KEYS, org) ? org : null);
    }

    Long organizationOf(Long companyId) {
        if (companyId == null) return null;
        Long cached = orgOfCompany.getIfPresent(companyId);
        if (cached != null) return cached;
        List<Long> rows = jdbc.queryForList("SELECT organization_id FROM companies WHERE id = ?", Long.class, companyId);
        if (rows.isEmpty() || rows.get(0) == null) return null;
        orgOfCompany.put(companyId, rows.get(0));
        return rows.get(0);
    }
}
