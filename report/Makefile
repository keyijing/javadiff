LATEX := xelatex
TARGET := report

.PHONY: all pdf clean

all: pdf

pdf: $(TARGET).pdf

$(TARGET).pdf: $(TARGET).tex
	$(LATEX) -interaction=nonstopmode -halt-on-error $(TARGET).tex
	$(LATEX) -interaction=nonstopmode -halt-on-error $(TARGET).tex

clean:
	rm -f $(TARGET).aux $(TARGET).log $(TARGET).out $(TARGET).toc \
	      $(TARGET).fls $(TARGET).fdb_latexmk $(TARGET).synctex.gz \
	      $(TARGET).bbl $(TARGET).blg $(TARGET).pdf
