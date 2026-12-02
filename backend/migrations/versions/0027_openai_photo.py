"""Allow OpenAI photo consent and distinguish billable quota pools."""

from alembic import op

revision = "0027_openai_photo"
down_revision = "0026_ledger_review"
branch_labels = None
depends_on = None


def _replace_constraints(providers, pool_condition):
    for table in ("ai_pools", "ai_photo_consents"):
        constraint = op.f(f"{table}_provider_check")
        op.drop_constraint(constraint, table, schema="app", type_="check")
        op.create_check_constraint(constraint, table, f"provider IN ({providers})", schema="app")
    constraint = op.f("ai_pools_free_only_check")
    op.drop_constraint(constraint, "ai_pools", schema="app", type_="check")
    op.create_check_constraint(constraint, "ai_pools", pool_condition, schema="app")


def upgrade():
    _replace_constraints("'mock','gemini','openai'", "free_only = (provider <> 'openai')")


def downgrade():
    # Validating the old checks refuses downgrade when OpenAI history exists.
    # The migration transaction preserves all quota and consent rows.
    _replace_constraints("'mock','gemini'", "free_only")
