"""按角色任务快照选择本轮模型。"""

from typing import Literal

from aichat.adapters.chat_completions import ModelFailure
from aichat.config import ModelService


class RoleModelMissing(ModelFailure):
    """角色选中的模型已离开服务目录。"""

    def __init__(self, *, stage: Literal['prepare', 'reply']) -> None:
        super().__init__('当前角色的模型已从服务目录移除，请修改好友设置')
        self.stage = stage


def select_role_model(*, snapshot: dict, stage: Literal['prepare', 'reply']) -> ModelService:
    """使用任务认领时保存的角色配置和模型目录。"""
    stored = snapshot['models'].get(snapshot['role'][f'{stage}_model'])
    if stored is None:
        raise RoleModelMissing(stage = stage)
    return ModelService.model_validate(obj = stored)
