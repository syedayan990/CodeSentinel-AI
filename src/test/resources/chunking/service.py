"""Order service.

def not_a_function(): this is inside the module docstring
"""
import logging
from dataclasses import dataclass

log = logging.getLogger(__name__)


@dataclass
class Order:
    """An order; def fake(): stays text."""
    id: int
    total: float = 0.0

    # Charged in cents to avoid rounding.
    def cents(self) -> int:
        def round_half(value):
            return int(value + 0.5)
        return round_half(self.total * 100)

    @property
    def label(self):
        return f"order {self.id}"


@app.route("/orders",
           methods=["POST"])
async def create(request):
    data = await request.json()
    return Order(**data)


if __name__ == "__main__":
    print(create)
