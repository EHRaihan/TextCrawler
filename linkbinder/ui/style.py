"""Minimal all-white theme."""

from PySide6.QtGui import QColor, QPalette

WHITE = "#FFFFFF"
BORDER = "#E5E7EB"
INK = "#111827"
MUTED = "#6B7280"
SUBTLE = "#F9FAFB"

STYLESHEET = f"""
QWidget {{
    background: {WHITE};
    color: {INK};
    font-family: "Segoe UI", "SF Pro Text", "Helvetica Neue", Arial, sans-serif;
    font-size: 13px;
}}
QLabel#appTitle {{ font-size: 20px; font-weight: 600; }}
QLabel#muted, QLabel#hint {{ color: {MUTED}; }}
QLabel#hint {{ font-size: 12px; }}
QLabel#section {{ font-size: 11px; font-weight: 600; color: {MUTED}; letter-spacing: 0.5px; }}
QLabel#rowNum {{ color: {MUTED}; font-size: 12px; }}

QLineEdit, QPlainTextEdit, QListWidget, QSpinBox, QDoubleSpinBox, QComboBox {{
    border: 1px solid {BORDER};
    border-radius: 6px;
    padding: 6px 8px;
    background: {WHITE};
    selection-background-color: {BORDER};
    selection-color: {INK};
}}
QLineEdit:focus, QPlainTextEdit:focus, QListWidget:focus, QSpinBox:focus, QDoubleSpinBox:focus, QComboBox:focus {{
    border: 1px solid #9CA3AF;
}}
QLineEdit:disabled {{ color: #9CA3AF; background: {SUBTLE}; }}
QListWidget {{ padding: 2px; }}
QListWidget::item {{ border-bottom: 1px solid #F3F4F6; }}
QListWidget::item:selected {{ background: {SUBTLE}; color: {INK}; }}
QPlainTextEdit#log {{
    font-family: "Cascadia Mono", "Consolas", "SF Mono", Menlo, monospace;
    font-size: 11.5px; color: #374151; background: {SUBTLE};
}}

QPushButton {{
    border: 1px solid {BORDER};
    border-radius: 6px;
    padding: 7px 14px;
    background: {WHITE};
}}
QPushButton:hover {{ background: {SUBTLE}; border-color: #D1D5DB; }}
QPushButton:pressed {{ background: #F3F4F6; }}
QPushButton:disabled {{ color: #9CA3AF; background: {WHITE}; }}
QPushButton#primary {{
    background: {INK}; color: {WHITE}; border: 1px solid {INK};
    font-size: 14px; font-weight: 600; padding: 11px 18px;
}}
QPushButton#primary:hover {{ background: #1F2937; }}
QPushButton#primary:disabled {{ background: #D1D5DB; border-color: #D1D5DB; color: {WHITE}; }}

QToolButton#rowBtn {{
    border: none; border-radius: 4px; padding: 2px 6px; color: {MUTED}; background: transparent;
}}
QToolButton#rowBtn:hover {{ background: #F3F4F6; color: {INK}; }}
QToolButton#collapser {{ border: none; font-weight: 600; padding: 4px 0; background: transparent; }}

QProgressBar {{
    border: 1px solid {BORDER}; border-radius: 4px; background: {SUBTLE};
    max-height: 8px; min-height: 8px; text-align: center; color: transparent;
}}
QProgressBar::chunk {{ background: {INK}; border-radius: 3px; }}

QFrame#card {{ border: 1px solid {BORDER}; border-radius: 10px; }}
QFrame#card QLabel, QFrame#card QCheckBox {{ background: transparent; }}
QScrollArea {{ border: none; }}
QSplitter::handle {{ background: {WHITE}; }}
QCheckBox {{ spacing: 8px; }}
QCheckBox::indicator {{
    width: 14px; height: 14px; border: 1px solid #9CA3AF; border-radius: 4px; background: {WHITE};
}}
QCheckBox::indicator:hover {{ border-color: {INK}; }}
QCheckBox::indicator:checked {{ background: {INK}; border: 1px solid {INK}; }}
QListWidget QLabel, QListWidget QWidget {{ background: transparent; }}
"""


def light_palette() -> QPalette:
    p = QPalette()
    white, ink = QColor(WHITE), QColor(INK)
    for role in (QPalette.ColorRole.Window, QPalette.ColorRole.Base, QPalette.ColorRole.Button,
                 QPalette.ColorRole.AlternateBase, QPalette.ColorRole.ToolTipBase):
        p.setColor(role, white)
    for role in (QPalette.ColorRole.WindowText, QPalette.ColorRole.Text, QPalette.ColorRole.ButtonText,
                 QPalette.ColorRole.ToolTipText):
        p.setColor(role, ink)
    p.setColor(QPalette.ColorRole.Highlight, QColor(BORDER))
    p.setColor(QPalette.ColorRole.HighlightedText, ink)
    p.setColor(QPalette.ColorRole.PlaceholderText, QColor("#9CA3AF"))
    return p
