"""Allow Nemesis activation at the current database revision."""

from alembic import op

revision = "0028_nemesis_activation"
down_revision = "0027_openai_photo"
branch_labels = None
depends_on = None


def _replace_activation(expected_revision):
    op.execute(f"""
    CREATE OR REPLACE FUNCTION app.e8n_activate(p_epoch uuid) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    BEGIN
        PERFORM 1 FROM app.installation_state WHERE id=1 AND sync_epoch=p_epoch FOR SHARE;
        IF NOT FOUND OR NOT app.e8n_runtime_ready()
        OR (SELECT array_agg(version_num) FROM app.alembic_version)
            IS DISTINCT FROM ARRAY['{expected_revision}']::varchar[]
        OR NOT EXISTS(
            SELECT 1 FROM pg_roles WHERE rolname='calorie_app_nemesis_finalizer'
            AND NOT rolcanlogin AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole
            AND NOT rolreplication AND NOT rolbypassrls
        )
        OR NOT has_function_privilege(
            'calorie_app_nemesis_finalizer', 'app.e8n_finalize_batch(integer)', 'EXECUTE'
        )
        OR EXISTS(
            SELECT 1 FROM app.nemesis_challenges WHERE sync_epoch<>p_epoch AND status<>'cancelled'
        )
        THEN
            RAISE EXCEPTION 'Nemesis activation preconditions unavailable' USING ERRCODE='55000';
        END IF;
        UPDATE app.nemesis_control SET sync_epoch=p_epoch,enabled=true,
            schema_revision='0024_e9_history_graph',initializer_revision='0021_initializer_v1',
            projector_revision='0024_projection_v1',finalizer_revision='0021_finalizer_v1'
        WHERE id=1;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Nemesis control unavailable' USING ERRCODE='55000';
        END IF;
    END $$;
    """)


def upgrade():
    _replace_activation(revision)


def downgrade():
    # Restore the definition inherited by 0027 from 0026.
    _replace_activation("0026_ledger_review")
