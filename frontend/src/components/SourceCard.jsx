import api from "../services/api";


function SourceCard({ sources }) {


    if (!sources || sources.length === 0) {
        return null;
    }


    const openSource = async (source) => {

        try {

            const response = await api.get(
                `/api/v1/documents/${source.documentId}/file`,
                {
                    responseType: "blob"
                }
            );


            const fileBlob = new Blob(
                [response.data],
                {
                    type: "application/pdf"
                }
            );


            const fileURL =
                URL.createObjectURL(fileBlob);


            window.open(
                `${fileURL}#page=${source.pageNumber}`,
                "_blank"
            );

        }
        catch (error) {

            console.log(
                "Source open error:",
                error
            );

        }

    };


    return (

        <div
            style={{
                marginTop: "15px",
                padding: "10px",
                border: "1px solid #ddd",
                borderRadius: "8px"
            }}
        >


            <h4>
                📚 Sources
            </h4>


            {
                sources.map((source, index) => (

                    <div
                        key={index}
                        style={{
                            border: "1px solid #eee",
                            padding: "10px",
                            marginBottom: "10px",
                            borderRadius: "6px"
                        }}
                    >


                        <p>
                            📄 {source.fileName}
                        </p>


                        <p>
                            📌 Page: {source.pageNumber}
                        </p>


                        <button
                            onClick={() => openSource(source)}
                        >
                            Open Source
                        </button>


                    </div>

                ))
            }


        </div>

    );

}


export default SourceCard;