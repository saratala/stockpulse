# Runs the GoFin market-radar pipeline for StockPulse.
#
# The GoFin source tree is bind-mounted at /gofin at runtime (see docker-compose.yml),
# so this image only carries Python and GoFin's dependencies plus the runner script.
FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

# Same dependency set as GoFin's requirements.txt; tzdata for zoneinfo scheduling.
RUN pip install \
    "requests>=2.31" \
    "beautifulsoup4>=4.12" \
    "pandas>=2.1" \
    "Jinja2>=3.1" \
    "PyYAML>=6.0" \
    "yfinance>=0.2.58" \
    "tzdata"

WORKDIR /runner
COPY runner.py export_signals.py ./

CMD ["python", "/runner/runner.py"]
