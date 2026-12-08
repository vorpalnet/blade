package org.vorpal.blade.applications.recordings;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// A quality form: the questions an evaluator answers about one call, in sections,
/// each with a weight. Defined in the app's settings; an evaluation keeps a copy of
/// the form as it was scored ([EvaluationStore]), so changing a form never changes a
/// score already given.
///
/// How a score is reached is [Evaluations#score].
public class EvaluationForm implements Serializable {
	private static final long serialVersionUID = 1L;

	/// How a question is answered.
	public enum Kind {
		/// Yes earns the weight, no earns nothing.
		YES_NO,
		/// 0 to `scale` points, earning that share of the weight.
		SCALE
	}

	private String name;
	private String description;
	private List<Section> sections = new ArrayList<>();

	@JsonPropertyDescription("The form's name as evaluators pick it, e.g. Inbound service call. Unique among forms.")
	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	@JsonPropertyDescription("What the form is for and when to use it.")
	public String getDescription() {
		return description;
	}

	public void setDescription(String description) {
		this.description = description;
	}

	@JsonPropertyDescription("The form's sections, in order.")
	public List<Section> getSections() {
		return sections;
	}

	public void setSections(List<Section> sections) {
		this.sections = (sections == null) ? new ArrayList<>() : sections;
	}

	/// Every question, in order.
	List<Question> questions() {
		List<Question> out = new ArrayList<>();
		for (Section s : sections) {
			if (s.getQuestions() != null) {
				out.addAll(s.getQuestions());
			}
		}
		return out;
	}

	public static class Section implements Serializable {
		private static final long serialVersionUID = 1L;

		private String title;
		private List<Question> questions = new ArrayList<>();

		public Section() {
		}

		public Section(String title, List<Question> questions) {
			this.title = title;
			this.questions = questions;
		}

		@JsonPropertyDescription("The section's heading, e.g. Opening.")
		public String getTitle() {
			return title;
		}

		public void setTitle(String title) {
			this.title = title;
		}

		@JsonPropertyDescription("The section's questions, in order.")
		public List<Question> getQuestions() {
			return questions;
		}

		public void setQuestions(List<Question> questions) {
			this.questions = (questions == null) ? new ArrayList<>() : questions;
		}
	}

	public static class Question implements Serializable {
		private static final long serialVersionUID = 1L;

		private String id;
		private String text;
		private Kind kind = Kind.YES_NO;
		private int scale = 5;
		private int weight = 1;
		private boolean allowNa;
		private boolean fatal;

		public Question() {
		}

		public Question(String id, String text, Kind kind, int weight, boolean allowNa, boolean fatal) {
			this.id = id;
			this.text = text;
			this.kind = kind;
			this.weight = weight;
			this.allowNa = allowNa;
			this.fatal = fatal;
		}

		@JsonPropertyDescription("A short id, unique in the form, that answers are stored under, e.g. greeting. Never "
				+ "reuse one for a different question.")
		public String getId() {
			return id;
		}

		public void setId(String id) {
			this.id = id;
		}

		@JsonPropertyDescription("The question as the evaluator reads it.")
		public String getText() {
			return text;
		}

		public void setText(String text) {
			this.text = text;
		}

		@JsonPropertyDescription("YES_NO, or SCALE: 0 to scale points.")
		public Kind getKind() {
			return kind;
		}

		public void setKind(Kind kind) {
			this.kind = (kind == null) ? Kind.YES_NO : kind;
		}

		@JsonPropertyDescription("The top of a SCALE question, e.g. 5. Ignored for YES_NO.")
		public int getScale() {
			return scale;
		}

		public void setScale(int scale) {
			this.scale = scale;
		}

		@JsonPropertyDescription("How much the question counts toward the score, against the other questions' weights.")
		public int getWeight() {
			return weight;
		}

		public void setWeight(int weight) {
			this.weight = weight;
		}

		@JsonPropertyDescription("Whether the evaluator may answer N/A, which leaves the question out of the score.")
		public boolean isAllowNa() {
			return allowNa;
		}

		public void setAllowNa(boolean allowNa) {
			this.allowNa = allowNa;
		}

		@JsonPropertyDescription("A no (or 0 on a scale) scores the whole call 0, as for a missed compliance statement.")
		public boolean isFatal() {
			return fatal;
		}

		public void setFatal(boolean fatal) {
			this.fatal = fatal;
		}
	}
}
