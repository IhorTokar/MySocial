"""Нейромережева модель ранжування стрічки (learning to rank).

Вхід — ті самі ознаки кандидата, з яких сервер складає гібридну оцінку:
популярність, item-CF, графова подібність, семантика, свіжість і підписка на автора.
Вихід — оцінка того, наскільки ймовірно, що людина вподобає допис.

Модель — багатошаровий перцептрон 6 → 32 → 16 → 1 (ReLU, dropout). Навчається списковою
функцією втрат ListNet (Cao et al., 2007): для кожного користувача softmax по всіх його
кандидатах порівнюється з розподілом «правильних» дописів. Тобто мережа вчиться саме
впорядковувати стрічку кожної людини, а не окремо вгадувати кожен лайк.

Чиста математика на PyTorch, без FastAPI — тому легко перевіряється окремо.
"""
from __future__ import annotations

import datetime as dt
import math
import os
import random
import threading
from dataclasses import dataclass

import torch
from torch import nn

FEATURES = ["popularity", "itemCf", "graphSim", "semantic", "recency", "followed"]
HIDDEN = (32, 16)
DROPOUT = 0.1
LEARNING_RATE = 3e-3
WEIGHT_DECAY = 1e-4
GROUPS_PER_BATCH = 16
VALIDATION_SHARE = 0.2
PATIENCE = 15


class RankerNet(nn.Module):
    def __init__(self, inputs: int = len(FEATURES)):
        super().__init__()
        layers: list[nn.Module] = []
        size = inputs
        for hidden in HIDDEN:
            layers += [nn.Linear(size, hidden), nn.ReLU(), nn.Dropout(DROPOUT)]
            size = hidden
        layers.append(nn.Linear(size, 1))
        self.net = nn.Sequential(*layers)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.net(x).squeeze(-1)


def listnet_loss(logits: torch.Tensor, labels: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
    """ListNet top-1: перехресна ентропія між softmax оцінок і розподілом правильних дописів.

    logits, labels, mask — [групи, кандидати]; mask = False для доповнення до однакової довжини.
    """
    logits = logits.masked_fill(~mask, float("-inf"))
    log_p = torch.log_softmax(logits, dim=1)
    target = labels / labels.sum(dim=1, keepdim=True)
    return -(target * log_p.masked_fill(~mask, 0.0)).sum(dim=1).mean()


def _pad(groups: list[tuple[torch.Tensor, torch.Tensor]]) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
    width = max(len(y) for _, y in groups)
    x = torch.zeros(len(groups), width, groups[0][0].shape[1])
    y = torch.zeros(len(groups), width)
    mask = torch.zeros(len(groups), width, dtype=torch.bool)
    for g, (gx, gy) in enumerate(groups):
        n = len(gy)
        x[g, :n] = gx
        y[g, :n] = gy
        mask[g, :n] = True
    return x, y, mask


@dataclass
class TrainReport:
    examples: int
    positives: int
    groups: int
    train_groups: int
    validation_groups: int
    epochs: int
    best_epoch: int
    train_loss: float
    validation_loss: float
    parameters: int
    trained_at: str

    def as_dict(self) -> dict:
        return {
            "examples": self.examples,
            "positives": self.positives,
            "groups": self.groups,
            "trainGroups": self.train_groups,
            "validationGroups": self.validation_groups,
            "epochs": self.epochs,
            "bestEpoch": self.best_epoch,
            "trainLoss": round(self.train_loss, 4),
            "validationLoss": round(self.validation_loss, 4),
            "parameters": self.parameters,
            "trainedAt": self.trained_at,
            "architecture": f"{len(FEATURES)} → " + " → ".join(map(str, HIDDEN)) + " → 1, ReLU, dropout "
                            + str(DROPOUT),
            "loss": "ListNet",
            "features": FEATURES,
        }


class Ranker:
    """Навчена модель разом із нормуванням ознак; зберігається у файл і підхоплюється після перезапуску."""

    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.net: RankerNet | None = None
        self.mean = torch.zeros(len(FEATURES))
        self.std = torch.ones(len(FEATURES))
        self.report: TrainReport | None = None
        if path and os.path.exists(path):
            self._load()

    # ---------- навчання ----------

    def train(self, features: list[list[float]], labels: list[int], groups: list[int],
              seed: int = 42, max_epochs: int = 200) -> dict:
        if not (len(features) == len(labels) == len(groups)) or not features:
            raise ValueError("features, labels і groups мають бути однакової ненульової довжини")
        if any(len(f) != len(FEATURES) for f in features):
            raise ValueError(f"кожен кандидат має {len(FEATURES)} ознак: {', '.join(FEATURES)}")

        torch.manual_seed(seed)
        rnd = random.Random(seed)
        x_all = torch.tensor(features, dtype=torch.float32)
        y_all = torch.tensor(labels, dtype=torch.float32)

        # групи (користувачі) з хоча б одним правильним дописом — інакше списковій втраті нема чого вчити
        by_group: dict[int, list[int]] = {}
        for i, g in enumerate(groups):
            by_group.setdefault(g, []).append(i)
        usable = [idx for idx in by_group.values() if y_all[idx].sum() > 0]
        if len(usable) < 2:
            raise ValueError("потрібно щонайменше 2 користувачі з правильними дописами")
        rnd.shuffle(usable)
        n_val = max(1, int(len(usable) * VALIDATION_SHARE))
        val_idx, train_idx = usable[:n_val], usable[n_val:]

        flat_train = torch.tensor([i for idx in train_idx for i in idx])
        mean = x_all[flat_train].mean(dim=0)
        std = x_all[flat_train].std(dim=0).clamp_min(1e-6)

        def tensors(idx_groups):
            return [((x_all[idx] - mean) / std, y_all[idx]) for idx in idx_groups]

        train_groups = tensors(train_idx)
        val_x, val_y, val_mask = _pad(tensors(val_idx))

        net = RankerNet()
        optimizer = torch.optim.Adam(net.parameters(), lr=LEARNING_RATE, weight_decay=WEIGHT_DECAY)
        best_state, best_val, best_epoch, bad, epoch = None, math.inf, 0, 0, 0
        train_loss = math.inf
        for epoch in range(1, max_epochs + 1):
            net.train()
            rnd.shuffle(train_groups)
            losses = []
            for start in range(0, len(train_groups), GROUPS_PER_BATCH):
                bx, by, bm = _pad(train_groups[start:start + GROUPS_PER_BATCH])
                optimizer.zero_grad()
                loss = listnet_loss(net(bx), by, bm)
                loss.backward()
                optimizer.step()
                losses.append(loss.item())
            train_loss = sum(losses) / len(losses)

            net.eval()
            with torch.no_grad():
                val_loss = listnet_loss(net(val_x), val_y, val_mask).item()
            if val_loss < best_val - 1e-5:
                best_val, best_epoch, bad = val_loss, epoch, 0
                best_state = {k: v.clone() for k, v in net.state_dict().items()}
            else:
                bad += 1
                if bad >= PATIENCE:   # рання зупинка: перевірочні втрати перестали зменшуватися
                    break
        net.load_state_dict(best_state)
        net.eval()

        report = TrainReport(
            examples=len(features), positives=int(y_all.sum().item()), groups=len(by_group),
            train_groups=len(train_idx), validation_groups=len(val_idx), epochs=epoch, best_epoch=best_epoch,
            train_loss=train_loss, validation_loss=best_val,
            parameters=sum(p.numel() for p in net.parameters()),
            trained_at=dt.datetime.now().isoformat(timespec="seconds"))
        with self.lock:
            self.net, self.mean, self.std, self.report = net, mean, std, report
            self._save()
        return report.as_dict()

    # ---------- використання ----------

    @property
    def trained(self) -> bool:
        return self.net is not None

    def score(self, features: list[list[float]]) -> list[float]:
        """Оцінки в (0, 1): більше — вище в стрічці."""
        with self.lock:
            if self.net is None:
                raise RuntimeError("модель ще не навчена")
            if not features:
                return []
            x = (torch.tensor(features, dtype=torch.float32) - self.mean) / self.std
            with torch.no_grad():
                return torch.sigmoid(self.net(x)).tolist()

    def info(self) -> dict:
        with self.lock:
            if self.report is None:
                return {"trained": False, "features": FEATURES}
            return {"trained": True, **self.report.as_dict()}

    # ---------- збереження ----------

    def _save(self):
        if not self.path:
            return
        os.makedirs(os.path.dirname(self.path) or ".", exist_ok=True)
        torch.save({"state": self.net.state_dict(), "mean": self.mean, "std": self.std,
                    "report": self.report.__dict__}, self.path)

    def _load(self):
        data = torch.load(self.path, weights_only=False)
        net = RankerNet()
        net.load_state_dict(data["state"])
        net.eval()
        self.net, self.mean, self.std = net, data["mean"], data["std"]
        self.report = TrainReport(**data["report"])