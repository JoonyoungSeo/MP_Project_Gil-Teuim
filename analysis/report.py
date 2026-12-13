"""Markdown report and PNG figure generator for the Gil-Teuim analysis pipeline."""

from __future__ import annotations

from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

from .buildings import EXTERNAL_TEST_BUILDINGS, LOBBY_REID_BUILDING_ID
from .preprocess import GRAVITY_STD
from .schema import POSITIVE_CLASSES, TARGET_CLASSES, PreprocessedSession, PredictedEvent, SessionData

plt.rcParams["axes.unicode_minus"] = False


def _fmt_float(val: Optional[float], digits: int = 3) -> str:
    if val is None or (isinstance(val, float) and not np.isfinite(val)):
        return "N/A"
    return f"{val:.{digits}f}"


def _fmt_pct(val: Optional[float]) -> str:
    if val is None or (isinstance(val, float) and not np.isfinite(val)):
        return "N/A"
    return f"{val * 100.0:.1f}%"


def _plot_ablation_f1(results: Dict[str, Any], out_path: Path) -> Optional[str]:
    splits = [s for s in ("val", "test_internal", "test_external") if s in results["ablation_splits"]]
    if not splits:
        return None

    model_names = results["model_names"]
    n_splits = len(splits)
    fig, axes = plt.subplots(1, n_splits, figsize=(max(6.0, 5.2 * n_splits), 4.4), sharey=True)
    if n_splits == 1:
        axes = [axes]

    x = np.arange(len(model_names))
    w = 0.36
    for ax, split_name in zip(axes, splits):
        split_data = results["ablation_splits"][split_name]
        win_f1 = [split_data[m]["window"]["two_pos_macro_f1"] for m in model_names]
        ev_f1 = [split_data[m]["event"]["overall"]["two_pos_macro_f1"] for m in model_names]
        b1 = ax.bar(x - w / 2, win_f1, width=w, label="Window 2-Pos F1", color="#2563eb")
        b2 = ax.bar(x + w / 2, ev_f1, width=w, label="Event 2-Pos F1 (IoU>=0.5)", color="#16a34a")
        ax.set_title(f"Split: {split_name}")
        ax.set_xticks(x)
        ax.set_xticklabels(model_names, rotation=28, ha="right", fontsize=9)
        ax.set_ylim(0.0, 1.08)
        ax.grid(axis="y", linestyle="--", alpha=0.4)
        for bars in (b1, b2):
            for bar in bars:
                h = bar.get_height()
                ax.annotate(f"{h:.2f}", (bar.get_x() + bar.get_width() / 2, h),
                            ha="center", va="bottom", fontsize=7.5, xytext=(0, 2), textcoords="offset points")
    axes[0].set_ylabel("Macro F1 (Elevator & Escalator)")
    axes[-1].legend(loc="lower right", fontsize=8)
    fig.suptitle("Ablation Study: Window vs Event Two-Positive Macro F1", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_confusion_matrices(results: Dict[str, Any], primary_split: str, out_path: Path) -> Optional[str]:
    split_data = results["ablation_splits"].get(primary_split)
    if not split_data or "baseline" not in split_data or "full" not in split_data:
        return None

    fig, axes = plt.subplots(1, 2, figsize=(9.2, 4.2))
    for ax, mname in zip(axes, ("baseline", "full")):
        cm = np.array(split_data[mname]["window"]["confusion_matrix"], dtype=np.int64)
        row_sums = np.maximum(cm.sum(axis=1, keepdims=True), 1)
        cm_norm = cm / row_sums
        im = ax.imshow(cm_norm, vmin=0.0, vmax=1.0, cmap="Blues")
        ax.set_title(f"{mname} ({primary_split})")
        ax.set_xticks(range(len(TARGET_CLASSES)))
        ax.set_yticks(range(len(TARGET_CLASSES)))
        ax.set_xticklabels(TARGET_CLASSES)
        ax.set_yticklabels(TARGET_CLASSES)
        ax.set_xlabel("Predicted")
        ax.set_ylabel("True")
        for r in range(cm.shape[0]):
            for c in range(cm.shape[1]):
                val_txt = f"{cm[r, c]}\n({cm_norm[r, c]*100:.0f}%)"
                color = "white" if cm_norm[r, c] > 0.55 else "black"
                ax.text(c, r, val_txt, ha="center", va="center", color=color, fontsize=9)
    fig.suptitle("Window Confusion Matrix: Baseline vs Full (H1)", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_bootstrap_ci(results: Dict[str, Any], primary_split: str, out_path: Path) -> Optional[str]:
    boot_map = results.get("bootstrap_vs_baseline", {}).get(primary_split)
    if not boot_map:
        return None

    models = [m for m in results["model_names"] if m != "baseline" and m in boot_map]
    if not models:
        return None

    fig, axes = plt.subplots(1, 2, figsize=(10.5, max(3.5, 0.7 * len(models) + 1.8)), sharey=True)
    y = np.arange(len(models))
    for ax, key, title in (
        (axes[0], "window_pos_f1_diff", "Delta Window 2-Pos F1 (Model - Baseline)"),
        (axes[1], "event_pos_f1_diff", "Delta Event 2-Pos F1 (Model - Baseline)"),
    ):
        pts = [boot_map[m][key]["point"] for m in models]
        ci_lows = [boot_map[m][key]["ci_low"] for m in models]
        ci_highs = [boot_map[m][key]["ci_high"] for m in models]
        # Draw percentile interval [ci_low, ci_high] independently of pooled point estimate
        # so small exploratory bootstrap counts (e.g., B=1) never produce negative xerr!
        ax.hlines(y, ci_lows, ci_highs, colors="#64748b", linewidth=2.2, label="95% Percentile CI")
        for yi, lo_v, hi_v in zip(y, ci_lows, ci_highs):
            ax.plot([lo_v, lo_v], [yi - 0.12, yi + 0.12], color="#64748b", linewidth=1.6)
            ax.plot([hi_v, hi_v], [yi - 0.12, yi + 0.12], color="#64748b", linewidth=1.6)
        ax.scatter(pts, y, color="#1d4ed8", zorder=4, s=36, label="Pooled Estimate")
        ax.axvline(0.0, color="#ef4444", linestyle="--", linewidth=1.2, label="0 (No diff)")
        if key == "window_pos_f1_diff":
            ax.axvline(0.03, color="#16a34a", linestyle=":", linewidth=1.4, label="+0.03 (H1 threshold)")
        ax.set_title(title, fontsize=10)
        ax.set_yticks(y)
        ax.set_yticklabels(models)
        ax.grid(axis="x", linestyle="--", alpha=0.4)
        ax.legend(fontsize=8)
    fig.suptitle(f"Paired Session Bootstrap 95% CI ({primary_split})", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_failure_cases(
    sessions_by_id: Dict[str, SessionData],
    prep_by_id: Dict[str, PreprocessedSession],
    preds_by_sid: Dict[str, List[PredictedEvent]],
    failure_cases: Sequence[Dict[str, Any]],
    out_path: Path,
    max_plots: int = 4,
) -> Optional[str]:
    cases = list(failure_cases)[:max_plots]
    if not cases:
        return None

    fig, axes = plt.subplots(len(cases), 1, figsize=(10.5, 2.8 * len(cases)), squeeze=False)
    for row_i, case in enumerate(cases):
        ax = axes[row_i, 0]
        sid = case["session_id"]
        sess = sessions_by_id.get(sid)
        prep = prep_by_id.get(sid)
        if sess is None or prep is None or len(prep.t_grid_ns) == 0:
            ax.set_title(f"{sid}: signal unavailable")
            continue

        t0 = sess.start_elapsed_ns
        c_start = float(case["t_start_s"])
        c_end = float(case["t_end_s"])
        pad = 12.0
        t_rel = (prep.t_grid_ns - t0) * 1e-9
        mask = (t_rel >= c_start - pad) & (t_rel <= c_end + pad)
        if not np.any(mask):
            ax.set_title(f"{sid}: empty window")
            continue

        tm = t_rel[mask]
        az_dyn = prep.a_z_world[mask] - GRAVITY_STD
        prs = prep.prs[mask]
        prs_rel = prs - np.nanmedian(prs) if np.any(np.isfinite(prs)) else prs

        ax.plot(tm, az_dyn, color="#2563eb", linewidth=0.9, alpha=0.85, label="a_z_world - g (m/s^2)")
        ax.set_ylabel("a_z_dyn (m/s^2)", color="#2563eb", fontsize=8.5)
        ax2 = ax.twinx()
        ax2.plot(tm, prs_rel, color="#ea580c", linewidth=1.2, alpha=0.9, label="rel pressure (hPa)")
        ax2.set_ylabel("rel P (hPa)", color="#ea580c", fontsize=8.5)

        # Shade GT positive & non-ride events
        for ev in sess.events:
            es = (ev.t_start_ns - t0) * 1e-9
            ee = (ev.t_end_ns - t0) * 1e-9
            if ee < c_start - pad or es > c_end + pad:
                continue
            col = "#22c55e" if ev.target_class in POSITIVE_CLASSES else "#94a3b8"
            ax.axvspan(es, ee, color=col, alpha=0.18)
            ax.text((max(es, c_start - pad) + min(ee, c_end + pad)) / 2, ax.get_ylim()[1] * 0.85,
                    f"GT:{ev.kind}", fontsize=7.5, ha="center", color="#0f172a")

        # Shade predicted events
        for pe in preds_by_sid.get(sid, []):
            ps = (pe.t_start_ns - t0) * 1e-9
            pe_s = (pe.t_end_ns - t0) * 1e-9
            if pe_s < c_start - pad or ps > c_end + pad:
                continue
            ax.axvspan(ps, pe_s, color="#dc2626", alpha=0.15, hatch="//")

        kind_lbl = case.get("kind") or case.get("pred_kind")
        ov = f" over {case['overlapping_raw_kinds']}" if "overlapping_raw_kinds" in case else ""
        ax.set_title(
            f"[{case['type'].upper()}] {sid} ({case['building']}) | {kind_lbl}{ov} | {c_start:.1f}s - {c_end:.1f}s",
            fontsize=9.5,
        )
        ax.set_xlabel("Session elapsed time (s)", fontsize=8.5)
        ax.grid(True, linestyle="--", alpha=0.3)

    fig.suptitle("Failure Case Signal Timelines (Green=GT Positive, Gray=GT Non-Ride, Red Hatch=Predicted)", fontsize=10.5)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_lobby_reid(reid_res: Dict[str, Any], out_path: Path) -> Optional[str]:
    w_on = reid_res.get("with_wifi")
    w_off = reid_res.get("without_wifi")
    if not w_on or not w_off or not (w_on.get("available") or w_off.get("available")):
        return None

    metrics = [
        ("Arrival Floor Acc", "arrival_floor_accuracy", 0.85),
        ("Lobby Auto Prec", "lobby_auto_precision", 0.80),
        ("Lobby Auto Rate", "lobby_auto_rate", 0.70),
    ]
    labels = [m[0] for m in metrics]
    raw_on = [w_on.get(m[1]) for m in metrics]
    raw_off = [w_off.get(m[1]) for m in metrics]
    if all(v is None for v in raw_on + raw_off):
        return None

    x = np.arange(len(labels))
    width = 0.34
    win_s = reid_res.get("primary_wifi_max_age_s", 15.0)
    win_lbl = f"{int(win_s)}s" if float(win_s).is_integer() else f"{win_s:g}s"
    fig, ax = plt.subplots(figsize=(7.2, 4.2))

    labeled_off = False
    labeled_on = False
    for i, (v_off, v_on) in enumerate(zip(raw_off, raw_on)):
        for offset, val, color, lbl, is_on in (
            (-width / 2, v_off, "#64748b", "Without Wi-Fi (PRS+MAG)", False),
            (width / 2, v_on, "#0284c7", f"With Wi-Fi (t_recv<=t_b, <={win_lbl})", True),
        ):
            xi = x[i] + offset
            if val is None or (isinstance(val, float) and not np.isfinite(val)):
                ax.annotate(
                    "N/A",
                    (xi, 0.02),
                    ha="center",
                    va="bottom",
                    fontsize=8.0,
                    color="#64748b",
                    style="italic",
                )
            else:
                v_f = float(val)
                use_lbl = lbl if ((not labeled_on) if is_on else (not labeled_off)) else None
                if is_on:
                    labeled_on = True
                else:
                    labeled_off = True
                ax.bar([xi], [v_f], width=width, label=use_lbl, color=color)
                ax.annotate(
                    f"{v_f * 100.0:.1f}%",
                    (xi, v_f),
                    ha="center",
                    va="bottom",
                    fontsize=8.5,
                    xytext=(0, 2),
                    textcoords="offset points",
                )

    for i, (_, _, tgt) in enumerate(metrics):
        ax.hlines(tgt, i - 0.42, i + 0.42, colors="#16a34a", linestyles="--", linewidth=1.4,
                  label="Prereg Target" if i == 0 else None)
    ax.set_xticks(x)
    ax.set_xticklabels(labels)
    ax.set_ylim(0.0, 1.12)
    ax.set_ylabel("Ratio")
    ax.set_title("Entrance (Lobby) Re-Identification: With vs Without Fresh Wi-Fi")
    ax.grid(axis="y", linestyle="--", alpha=0.4)
    ax.legend(loc="lower right", fontsize=8.5)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def generate_report(
    results: Dict[str, Any],
    sessions_by_id: Dict[str, SessionData],
    prep_by_id: Dict[str, PreprocessedSession],
    preds_by_split_model: Dict[str, Dict[str, Dict[str, List[PredictedEvent]]]],
    out_dir: Path,
) -> Path:
    """Write figures/*.png and report.md into `out_dir`."""
    out_dir.mkdir(parents=True, exist_ok=True)
    fig_dir = out_dir / "figures"
    fig_dir.mkdir(parents=True, exist_ok=True)

    # Choose primary split for detailed breakdown/figures
    if "test_external" in results["ablation_splits"]:
        primary_split = "test_external"
    elif "test_internal" in results["ablation_splits"]:
        primary_split = "test_internal"
    else:
        primary_split = "val"

    fig_ablation = _plot_ablation_f1(results, fig_dir / "ablation_f1.png")
    fig_cm = _plot_confusion_matrices(results, primary_split, fig_dir / "confusion_matrix_full_vs_baseline.png")
    fig_boot = _plot_bootstrap_ci(results, primary_split, fig_dir / "bootstrap_ci.png")
    fig_reid = _plot_lobby_reid(results.get("lobby_reid", {}), fig_dir / "lobby_reid_comparison.png")

    # Collect failure cases from primary split and plot predictions from the EXACT model named
    primary_full_ev = results["ablation_splits"].get(primary_split, {}).get("full", {}).get("event", {})
    primary_base_ev = results["ablation_splits"].get(primary_split, {}).get("baseline", {}).get("event", {})
    failures = list(primary_full_ev.get("missed_cases", [])) + list(primary_full_ev.get("fp_cases", []))
    failure_model_label = "full"
    if not failures:
        failures = list(primary_base_ev.get("missed_cases", [])) + list(primary_base_ev.get("fp_cases", []))
        failure_model_label = "baseline"
    fig_fail = _plot_failure_cases(
        sessions_by_id,
        prep_by_id,
        preds_by_split_model.get(primary_split, {}).get(failure_model_label, {}),
        failures,
        fig_dir / "failure_cases_timeline.png",
    )

    lines: List[str] = []
    lines.append("# 길트임(Gil-Teuim) 분석 파이프라인 리포트")
    lines.append("")

    if results.get("is_synthetic_run"):
        lines.append(
            "> **주의 (합성 데이터 검증 결과)**: 이 리포트에는 **합성(Synthetic) 세션 데이터**가 포함되어 있습니다. "
            "**합성 데이터 실행 결과는 파이프라인 기능 검증용이며 실제 연구 결과가 아닙니다.**"
        )
        lines.append("")

    ext_bldg_label = ", ".join(sorted(EXTERNAL_TEST_BUILDINGS))
    lines.append("## 1. 실행 요약 및 외부 시험(건물 B) 잠금 상태")
    lines.append(f"- **분류기**: `{results['classifier_type']}`")
    lines.append(f"- **동결 해시 (SHA-256)**: `{results['freeze_hash']}`")
    lines.append(f"- **외부 시험 건물 B (`{ext_bldg_label}`) 상태**: `{results['external_test_status']}`")
    lines.append(f"- **비교 모델 수**: {len(results['model_names'])} (`{', '.join(results['model_names'])}`)")
    lines.append("")

    # Dataset & Split Summary
    lines.append("## 2. 세션 및 분할 요약")
    lines.append("| Split | Sessions | Buildings | Windows | EV Events | ES Events | Non-Ride hr | Synthetic |")
    lines.append("|---|---:|---|---:|---:|---:|---:|---|")
    for role in ("train", "val", "test_internal", "test_external"):
        info = results["split_summary"].get(role)
        if not info:
            continue
        bldgs = ", ".join(sorted(info["buildings"]))
        lines.append(
            f"| `{role}` | {info['n_sessions']} | {bldgs} | {info['n_windows']} | "
            f"{info['ev_events']} | {info['es_events']} | {info['non_ride_hours']:.2f} | "
            f"{'Yes' if info['any_synthetic'] else 'No'} |"
        )
    lines.append("")

    # Sensor quality table
    lines.append("### 2.1 센서 수집 품질 요약 (실효 Hz / 최대 공백 / 0.5 s 초과 공백 / 품질 경고)")
    lines.append("| Session | Building | Split | ACC Hz | GRV Hz | PRS Hz | Max Gap (ms) | Gaps > 0.5 s | Warnings |")
    lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|")
    warn_sessions: List[Dict[str, Any]] = []
    for s_info in results["session_quality_rows"]:
        n_warn = len(s_info.get("unit_warnings", [])) + len(s_info.get("warnings", []))
        if n_warn > 0:
            warn_sessions.append(s_info)
        lines.append(
            f"| `{s_info['session_id']}` | `{s_info['building']}` | `{s_info['split_role']}` | "
            f"{_fmt_float(s_info.get('acc_hz'), 1)} | {_fmt_float(s_info.get('grv_hz'), 1)} | "
            f"{_fmt_float(s_info.get('prs_hz'), 1)} | {_fmt_float(s_info.get('max_gap_ms'), 1)} | "
            f"{s_info.get('gaps_over_500ms', 0)} | {n_warn} |"
        )
    lines.append("")
    if warn_sessions:
        lines.append("#### 품질·단위·파싱 경고 발생 세션")
        for s_info in warn_sessions:
            msgs = list(s_info.get("unit_warnings", [])) + list(s_info.get("warnings", []))
            lines.append(f"- `{s_info['session_id']}` (`{s_info['building']}` / `{s_info['split_role']}`): " + "; ".join(msgs))
        lines.append("")

    # Main Ablation Table per split
    lines.append("## 3. 주 가설(H1) 및 분리 비교(Ablation) 결과")
    if fig_ablation:
        lines.append(f"![Ablation F1](figures/{fig_ablation})")
        lines.append("")

    for split_name in ("val", "test_internal", "test_external"):
        sdata = results["ablation_splits"].get(split_name)
        if not sdata:
            continue
        lines.append(f"### 3.{['val', 'test_internal', 'test_external'].index(split_name) + 1} 분할: `{split_name}`")
        lines.append(
            "| Model | Win 2-Pos F1 | Win F1 (±2s excl) | EV Win F1 | ES Win F1 | "
            "Ev 2-Pos F1 | EV Miss | ES Miss | FP/hr | Stairs+Door FP/hr | Det Lat (s) | Start Err (s) |"
        )
        lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
        for mname in results["model_names"]:
            mw = sdata[mname]["window"]
            mws = sdata[mname]["window_no_boundary_2s"]
            me = sdata[mname]["event"]
            lines.append(
                f"| `{mname}` | {_fmt_float(mw['two_pos_macro_f1'])} | {_fmt_float(mws['two_pos_macro_f1'])} | "
                f"{_fmt_float(mw['per_class'].get('elevator', {}).get('f1'))} | "
                f"{_fmt_float(mw['per_class'].get('escalator', {}).get('f1'))} | "
                f"{_fmt_float(me['overall']['two_pos_macro_f1'])} | "
                f"{me['per_class']['elevator']['missed']} | {me['per_class']['escalator']['missed']} | "
                f"{_fmt_float(me['fp_per_non_ride_hr'], 2)} | {_fmt_float(me['stairs_door_fp_per_hr'], 2)} | "
                f"{_fmt_float(me['first_detection_latency_median_s'], 2)} | "
                f"{_fmt_float(me['start_abs_error_median_s'], 2)} |"
            )
        lines.append("")

    if fig_cm:
        lines.append(f"![Confusion Matrix](figures/{fig_cm})")
        lines.append("")

    # Stairs & Wait/Pass dedicated confusion table
    lines.append(f"## 4. 계단(`stairs`) 및 대기·통과(`wait`/`pass`) 혼동 분석 (`{primary_split}`)")
    pdata = results["ablation_splits"].get(primary_split, {})
    lines.append("| Model | Raw Kind | Total Windows | Pred Neither | Pred Elevator | Pred Escalator | False Pos Rate |")
    lines.append("|---|---|---:|---:|---:|---:|---:|")
    for mname in ("baseline", "+gravity", "+pressure", "+context", "full"):
        if mname not in pdata:
            continue
        rconf = pdata[mname]["window"]["raw_kind_confusion"]
        for rkind in ("stairs", "wait", "pass", "moving_walk", "ordinary"):
            if rkind not in rconf:
                continue
            rc = rconf[rkind]
            lines.append(
                f"| `{mname}` | `{rkind}` | {rc['total']} | {rc['pred_neither']} | "
                f"{rc['pred_elevator']} | {rc['pred_escalator']} | {_fmt_pct(rc['positive_rate'])} |"
            )
    lines.append("")

    # Bootstrap CI & Preregistered H1 verdict
    lines.append(f"## 5. 세션 단위 짝지은 부트스트랩 95% CI 및 사전 등록 H1 판정 (`{primary_split}`)")
    if fig_boot:
        lines.append(f"![Bootstrap CI](figures/{fig_boot})")
        lines.append("")

    boot_map = results.get("bootstrap_vs_baseline", {}).get(primary_split, {})
    if boot_map:
        lines.append("| Model vs Baseline | Δ Win 2-Pos F1 | 95% CI | Excludes 0 | Δ Event 2-Pos F1 | 95% CI | Δ FP/hr |")
        lines.append("|---|---:|---|---|---:|---|---:|")
        for mname in results["model_names"]:
            if mname == "baseline" or mname not in boot_map:
                continue
            b = boot_map[mname]
            wf = b["window_pos_f1_diff"]
            ef = b["event_pos_f1_diff"]
            fp = b["fp_hr_diff"]
            fp_pt_str = f"{fp['point']:+.2f}" if fp.get("point") is not None else "N/A"
            lines.append(
                f"| `{mname}` | {wf['point']:+.3f} | [{wf['ci_low']:+.3f}, {wf['ci_high']:+.3f}] | "
                f"{'Yes' if wf['excludes_zero'] else 'No'} | {ef['point']:+.3f} | "
                f"[{ef['ci_low']:+.3f}, {ef['ci_high']:+.3f}] | {fp_pt_str} |"
            )
        lines.append("")

    h1 = results.get("h1_preregistration_verdict")
    if h1:
        lines.append(f"### 사전 등록 H1 판정 결과 (외부 시험 건물 B): **`{h1['verdict'].upper()}`**")
        lines.append(f"- 표본 충분 여부: `{h1['sufficient_sample']}` (세션 {h1['n_sessions']}개, EV {h1['gt_counts']['elevator']}회, ES {h1['gt_counts']['escalator']}회)")
        lines.append(f"- 부트스트랩 반복 수: `{h1.get('n_bootstrap')}` (사전 등록 최소 `{h1.get('required_bootstrap', 2000)}`, 충족: `{not h1.get('exploratory_bootstrap', False)}`)")
        lines.append(f"- Δ 두 양성 평균 F1: `{h1['delta_pos_f1']:+.4f}` (기준 `>= +0.03`: `{h1['checks']['delta_pos_f1_ge_0_03']}`)")
        lines.append(f"- 부트스트랩 95% CI: `[{h1['bootstrap_ci_low']:+.4f}, {h1['bootstrap_ci_high']:+.4f}]` (0 미포함 양수: `{h1['checks']['bootstrap_ci_excludes_zero_positive']}`)")
        lines.append(f"- 엘리베이터 사건 재현율 하락: `{h1['elevator_recall_drop']:+.4f}` (기준 `<= 0.05`: `{h1['checks']['elevator_recall_drop_le_0_05']}`)")
        lines.append(f"- 에스컬레이터 사건 재현율 하락: `{h1['escalator_recall_drop']:+.4f}` (기준 `<= 0.05`: `{h1['checks']['escalator_recall_drop_le_0_05']}`)")
        sd_delta = h1.get("stairs_door_fp_hr_delta")
        sd_delta_str = f"{sd_delta:+.2f}" if sd_delta is not None else "N/A (no exposure)"
        lines.append(f"- 계단/출입문 FP/hr 변화: `{sd_delta_str}` (악화 없음 `<= 0`: `{h1['checks']['stairs_door_fp_hr_no_worse']}`)")
    elif str(results.get("external_test_status", "")).startswith("UNLOCKED"):
        lines.append(
            "### 사전 등록 H1 판정 결과 (외부 시험 건물 B): **`INCONCLUSIVE`**\n"
            f"- 외부 시험 잠금이 해제되었으나 평가 가능한 건물 B(`{ext_bldg_label}`) 세션이 0개입니다."
        )
    else:
        lines.append(
            "### 사전 등록 H1 판정 결과: **외부 시험 건물 B 잠금 중 (`LOCKED`)**\n"
            "- 모델과 문턱이 `freeze_manifest.json`에 동결되었습니다. 실제 건물 B 평가 시 "
            "`--unlock-external-test --freeze-manifest <path>` 플래그로 잠금을 해제하세요."
        )
    lines.append("")

    # Secondary Analysis (a): Hard negatives
    hn = results.get("hard_negative_analysis")
    if hn:
        lines.append(f"## 6. 보조 분석 (a): 하드네거티브(`wait`/`pass`) 학습 포함 여부 영향 (`{hn['eval_split']}`)")
        lines.append("| Variant | Win 2-Pos F1 | Event 2-Pos F1 | Non-Ride FP/hr | Stairs+Door FP/hr | EV Missed | ES Missed |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|")
        for tag in ("with_hard_negatives", "without_hard_negatives"):
            item = hn.get(tag)
            if not item:
                continue
            lines.append(
                f"| `{tag}` | {_fmt_float(item['window']['two_pos_macro_f1'])} | "
                f"{_fmt_float(item['event']['overall']['two_pos_macro_f1'])} | "
                f"{_fmt_float(item['event']['fp_per_non_ride_hr'], 2)} | "
                f"{_fmt_float(item['event']['stairs_door_fp_per_hr'], 2)} | "
                f"{item['event']['per_class']['elevator']['missed']} | "
                f"{item['event']['per_class']['escalator']['missed']} |"
            )
        lines.append("")

    # Secondary Analysis (b): Lobby Re-ID
    reid = results.get("lobby_reid")
    if reid:
        win_s = reid.get("primary_wifi_max_age_s", 15.0)
        win_lbl = f"{int(win_s)}s" if float(win_s).is_integer() else f"{win_s:g}s"
        reid_bldg = (reid.get("with_wifi") or {}).get("target_building") or LOBBY_REID_BUILDING_ID
        reid_split = reid.get("eval_split", "test_internal")
        lines.append(f"## 7. 보조 분석 (b): 도면 없는 입구(로비) 재식별 — `{reid_bldg}` (`{reid_split}`, Wi-Fi 포함 vs 제외)")
        if reid_split == "train_loso":
            primary = reid["with_wifi"]
            lines.append(
                f"- 세션 단위 교차 평가(LOSO)에서 탐지기를 실행한 세션은 {primary['n_detector_sessions']}/"
                f"{primary['n_sessions_evaluated']}개입니다. 미탐 수는 이 세션에서만 집계합니다. "
                "평가 세션은 전처리 통계 산출, 탐지기 학습, 로비 템플릿 생성에서 제외합니다."
            )
            unavailable = reid.get("unavailable_detector_sessions", [])
            if unavailable and primary["n_sessions_evaluated"] >= 2:
                lines.append(f"- 평가 창 또는 학습 클래스 부족으로 탐지기 평가 불가 {len(unavailable)}개 세션 "
                             f"({', '.join(unavailable)}). 실제 탑승과 주석은 전체 집계에 포함합니다.")
            lines.append(
                f"- 실제 탑승 {primary['n_true_rides']}건 중 도착층 기록 {primary['n_true_with_arrival_gt']}건 "
                f"({_fmt_pct(primary['arrival_gt_completeness'])}), 출발 로비 기록 "
                f"{primary['n_true_with_lobby_gt']}건 ({_fmt_pct(primary['lobby_gt_completeness'])})"
            )
        lines.append(
            f"- Wi-Fi 규칙: 승차 전 수신 완료(`t_recv <= t_board`) 스캔 중 `t_seen >= t_board - {win_lbl}` 관측만 사용 "
            "(승차 이후 수신 스캔 사용 금지)."
        )
        lines.append("")
        if fig_reid:
            lines.append(f"![Lobby Re-ID](figures/{fig_reid})")
            lines.append("")
        lines.append("| Mode | True Rides | Missed | Abstained | Wi-Fi Hits | Arrival Floor Acc | Lobby Auto Precision | Lobby Auto Rate | Correct Coverage |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
        for key, label in (("with_wifi", f"With Wi-Fi (<= {win_lbl})"), ("without_wifi", "Without Wi-Fi (PRS+MAG)")):
            r = reid.get(key)
            if not r:
                continue
            lines.append(
                f"| {label} | {r.get('n_true_rides', 0)} | {r.get('n_missed_rides', 'N/A')} | "
                f"{r.get('n_abstained', 'N/A')} | {r.get('n_fresh_wifi_hits', 'N/A')} | "
                f"{_fmt_pct(r.get('arrival_floor_accuracy'))} | {_fmt_pct(r.get('lobby_auto_precision'))} | "
                f"{_fmt_pct(r.get('lobby_auto_rate'))} | {_fmt_pct(r.get('lobby_correct_coverage'))} |"
            )
        lines.append("")
        unavail_reason = (reid.get("with_wifi") or {}).get("unavailable_reason")
        if unavail_reason:
            lines.append(f"- 참고: 로비 재식별 미평가 사유 — `{unavail_reason}`")
            lines.append("")

        sens = reid.get("sensitivity_by_window_s", {})
        if sens:
            lines.append("### 7.1 Wi-Fi 관측 창 민감도 분석 (`t_recv <= t_board`, `t_seen >= t_board - W`)")
            lines.append("| Window W | Wi-Fi Hits | Arrival Floor Acc | Lobby Auto Precision | Lobby Auto Rate | Correct Coverage |")
            lines.append("|---|---:|---:|---:|---:|---:|")
            for wkey, r in sens.items():
                tag = f"**{wkey} (primary)**" if wkey == win_lbl else wkey
                lines.append(
                    f"| {tag} | {r.get('n_fresh_wifi_hits', 0)} | "
                    f"{_fmt_pct(r.get('arrival_floor_accuracy'))} | {_fmt_pct(r.get('lobby_auto_precision'))} | "
                    f"{_fmt_pct(r.get('lobby_auto_rate'))} | {_fmt_pct(r.get('lobby_correct_coverage'))} |"
                )
            lines.append("")

    # Failure cases
    lines.append(f"## 8. 실패 사례 목록 및 시각화 (`{primary_split}`, 모델: `{failure_model_label}`)")
    if failures:
        lines.append("| Type | Session | Building | Kind / Pred | Overlap Raw Kinds | Time (s) | Duration (s) |")
        lines.append("|---|---|---|---|---|---|---:|")
        for fc in failures[:20]:
            k = fc.get("kind") or fc.get("pred_kind") or ""
            ov = ", ".join(fc.get("overlapping_raw_kinds", [])) if "overlapping_raw_kinds" in fc else "-"
            lines.append(
                f"| `{fc['type']}` | `{fc['session_id']}` | `{fc['building']}` | `{k}` | "
                f"`{ov}` | {fc['t_start_s']:.1f}–{fc['t_end_s']:.1f} | {fc['duration_s']:.1f} |"
            )
        lines.append("")
        if fig_fail:
            lines.append(f"![Failure Cases](figures/{fig_fail})")
            lines.append("")
    else:
        lines.append("- 해당 분할에서 누락 또는 거짓 양성 사건이 없습니다.")
        lines.append("")

    # Export summary
    exp = results.get("model_export", {})
    lines.append("## 9. 모델 내보내기 및 Java 이식 참조 벡터")
    lines.append(f"- 모델 파일: `{exp.get('model_path', 'N/A')}`")
    lines.append(f"- Java 참조 벡터 파일: `{exp.get('vectors_path', 'N/A')}`")
    lines.append(f"- 스칼라 추론 검증 최대 오차: `{exp.get('scalar_verification_max_err', 'N/A')}`")
    lines.append("")

    report_path = out_dir / "report.md"
    report_path.write_text("\n".join(lines), encoding="utf-8")
    return report_path
