"""按账号和场景计算自主费用允许的最早执行时间。"""

from datetime import UTC, datetime
from decimal import Decimal

from sqlalchemy import select, union_all, update
from sqlalchemy.orm import Session

from aichat.config import ActivityOptions, SceneLimits
from aichat.contract import SyncKind
from aichat.modules.sync import current_projection, emit, projection_value
from aichat.storage.activity import ActivityLimits, RetrievalCall
from aichat.storage.database import Database
from aichat.storage.media import MediaCall
from aichat.storage.tables import ModelCall, ReplyTask


class ActivityBilling:
    """从三类实际调用取用量，普通用户回应仅留下费用记录。"""

    def __init__(self, *, database: Database, options: ActivityOptions):
        self.database = database
        self.options = options

    def limits(self, *, session: Session, account_id: str) -> SceneLimits:
        saved = session.get(entity = ActivityLimits, ident = account_id)
        return SceneLimits.model_validate(obj = saved.limits) if saved else self.options.limits

    def get(self, *, account_id: str) -> dict:
        with self.database.session() as session:
            return current_projection(
                session = session,
                account_id = account_id,
                kind = SyncKind.ACTIVITY_LIMITS,
                entity_id = account_id,
                fallback = self.base_limits(account_id = account_id),
            )

    def base_limits(self, *, account_id: str) -> dict:
        """未配置账号额度时，使用部署配置中的场景额度。"""
        return projection_value(
            kind = SyncKind.ACTIVITY_LIMITS,
            payload = self.options.limits.model_dump(mode = 'json') | {'id': account_id},
            seq = 0,
        )

    def save(self, *, account_id: str, limits: SceneLimits) -> dict:
        value = limits.model_dump(mode = 'json')
        with self.database.session(write = True) as session:
            session.merge(instance = ActivityLimits(account_id = account_id, limits = value))
            session.execute(statement = update(ReplyTask).where(
                ReplyTask.account_id == account_id, ReplyTask.status == 'queued',
            ).values(claim_after = 0))
            return emit(
                session = session,
                account_id = account_id,
                kind = 'activity_limits.upsert',
                entity_id = account_id,
                payload = value | {'id': account_id},
            )

    def _charges(self, *, session: Session, account_id: str, scene: str, since: float):
        cutoff = datetime.fromtimestamp(since, tz = UTC).isoformat()
        rows = union_all(*(
            select(call.created_at, call.estimated_cost)
            .where(
                call.account_id == account_id,
                call.created_at > cutoff,
                call.estimated_cost.is_not(None),
                call.autonomous_scene == scene,
            )
            for call in (ModelCall, MediaCall, RetrievalCall)
        ))
        return [
            (datetime.fromisoformat(created).timestamp(), amount)
            for created, cost in session.execute(statement = rows)
            if (amount := Decimal(cost)) > 0
        ]

    def earliest(
        self, *, session: Session, account_id: str, scene: str, continuing: bool, now: float
    ) -> float:
        """用量在恢复期内线性归还，续聊按最近一次计费时刻锚定透支间隔。"""
        limit = getattr(self.limits(session = session, account_id = account_id), scene)
        if not limit:
            return float('inf')
        recovery = self.options.recovery_seconds
        charges = self._charges(session = session, account_id = account_id, scene = scene, since = now - recovery)

        def used(at: float) -> Decimal:
            return sum(
                (amount * Decimal(str(max(0.0, 1 - (at - charged) / recovery))) for charged, amount in charges),
                start = Decimal('0'),
            )

        debt = used(now)
        if debt < limit:
            return now
        recent = max(charged for charged, _ in charges)
        if continuing:
            delay = min(
                self.options.debt_max_seconds,
                self.options.debt_delay_seconds * float(debt / limit),
            )
            return max(now, recent + delay)
        left, right = now, recent + recovery
        while right - left > 0.01:
            middle = (left + right) / 2
            if used(middle) < limit:
                right = middle
            else:
                left = middle
        return right
